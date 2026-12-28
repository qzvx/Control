"""Pure NumPy execution of the fixed B2-23 neural weights.

This mirrors ``neural_native.py`` without requiring Numba or LLVM. The same
float32 weights and output shapes are used; vectorised linear algebra replaces
the compiled scalar loops, which keeps the sidecar dependency list to NumPy
alone. The motor uses the bounded float32 tanh recurrence and the small
networks use exact float32 exponential SiLU, matching the compiled backend to
float32 rounding.
"""
from __future__ import annotations

import numpy as np


def _sigmoid(value):
    half = (np.float32(0.5) * value).astype(np.float32, copy=False)
    return (np.float32(0.5) + np.float32(0.5) * np.tanh(half)).astype(
        np.float32, copy=False
    )


def _tanh(value):
    return np.tanh(value).astype(np.float32, copy=False)


def _silu_smooth(value):
    return (value * _sigmoid(value)).astype(np.float32, copy=False)


def _sigmoid_exact(value):
    z = np.exp(-np.abs(value)).astype(np.float32, copy=False)
    denominator = np.float32(1.0) + z
    positive = np.float32(1.0) / denominator
    negative = z / denominator
    return np.where(value >= np.float32(0.0), positive, negative).astype(
        np.float32, copy=False
    )


def _silu_exact(value):
    return (value * _sigmoid_exact(value)).astype(np.float32, copy=False)


class NativeMotor:
    """NumPy counterpart of ``neural_native.NativeMotor``."""

    def __init__(self, assets, variant="pade9_vector"):
        if variant not in ("exact_blas", "pade9_vector", "pade7_vector"):
            raise ValueError("Unsupported experimental neural variant: " + str(variant))
        arrays = assets.arrays if hasattr(assets, "arrays") else assets

        def weight(name, transpose=False):
            value = arrays["motor." + name]
            if value.dtype != np.float32:
                raise ValueError("Learned motor weights must remain float32")
            return np.ascontiguousarray(value.T if transpose else value)

        self.variant = variant
        self.weights = (
            weight("input.0.weight", True),
            weight("input.0.bias"),
            weight("encoder.weight_ih_l0", True),
            weight("encoder.bias_ih_l0"),
            weight("encoder.weight_hh_l0"),
            weight("encoder.weight_hh_l0", True),
            weight("encoder.bias_hh_l0"),
            weight("trunk.0.weight", True),
            weight("trunk.0.bias"),
            weight("output.weight", True),
            weight("output.bias"),
        )
        self._hidden = np.zeros(96, np.float32)
        self._recurrent = np.zeros(288, np.float32)
        self._combined = np.zeros(158, np.float32)

    def motor(self, coarse, fine, dynamics):
        (
            input_weight,
            input_bias,
            input_gates,
            input_gate_bias,
            _recurrent_weight,
            recurrent_transpose,
            recurrent_bias,
            trunk_weight,
            trunk_bias,
            output_weight,
            output_bias,
        ) = self.weights

        tokens = coarse[0] @ input_weight + input_bias
        tokens = _silu_smooth(tokens)
        projected = tokens @ input_gates + input_gate_bias

        hidden = self._hidden
        hidden.fill(np.float32(0.0))
        recurrent = self._recurrent
        for row in range(70):
            np.dot(hidden, recurrent_transpose, out=recurrent)
            recurrent += recurrent_bias
            current = projected[row]
            reset = _sigmoid(current[:96] + recurrent[:96])
            update = _sigmoid(current[96:192] + recurrent[96:192])
            candidate = _tanh(
                current[192:288] + (reset * recurrent[192:288]).astype(np.float32)
            )
            hidden[:] = candidate + (hidden - candidate) * update

        combined = self._combined
        combined[:96] = hidden
        combined[96:150] = fine.reshape(-1)
        combined[150:] = dynamics.reshape(-1)
        encoded = _silu_smooth(combined @ trunk_weight + trunk_bias)
        coefficients = encoded @ output_weight + output_bias
        return encoded.reshape(1, 96), coefficients.reshape(16, 21, 2)


class NativeHeads:
    """NumPy counterpart of ``neural_native.NativeHeads`` with exact SiLU."""

    def __init__(self, assets, *, activation="exact"):
        if activation != "exact":
            raise ValueError("The NumPy backend implements only exact small-network SiLU")
        arrays = assets.arrays if hasattr(assets, "arrays") else assets

        def weight(name, transpose=False):
            value = arrays[name]
            if value.dtype != np.float32:
                raise ValueError("Learned neural weights must remain float32")
            return np.ascontiguousarray(value.T if transpose else value)

        unary = weight("motor.selection.unary.0.weight")
        pair = weight("motor.selection.pair.0.weight")
        self.choice_weights = (
            np.ascontiguousarray(unary[:, :96]),
            np.ascontiguousarray(unary[:, 96:].T),
            weight("motor.selection.unary.0.bias"),
            weight("motor.selection.unary.2.weight").reshape(64),
            weight("motor.selection.unary.2.bias"),
            weight("motor.selection.context.0.weight"),
            weight("motor.selection.context.0.bias"),
            np.ascontiguousarray(pair[:, 20:]),
            np.ascontiguousarray(pair[:, :20].T),
            weight("motor.selection.pair.0.bias"),
            weight("motor.selection.pair.2.weight").reshape(32),
            weight("motor.selection.pair.2.bias"),
        )
        self.hazard_weights = tuple(
            weight("events.hazard." + name)
            for name in ("0.weight", "0.bias", "2.weight", "2.bias", "4.weight", "4.bias")
        )
        self.brake_weights = tuple(
            weight("events." + name)
            for name in (
                "encoder.0.weight",
                "encoder.0.bias",
                "encoder.2.weight",
                "encoder.2.bias",
                "brake.weight",
                "brake.bias",
                "frequency.weight",
                "frequency.bias",
            )
        )

    def choice(self, encoded, unary_geometry, pairs, previous_valid):
        (
            unary_latent,
            unary_geometry_weight,
            unary_bias,
            unary_output,
            unary_output_bias,
            context_weight,
            context_bias,
            pair_context,
            pair_geometry,
            pair_bias,
            pair_output,
            pair_output_bias,
        ) = self.choice_weights
        shared = encoded[0] @ unary_latent.T + unary_bias
        unary = unary_geometry[0] @ unary_geometry_weight + shared[None, :]
        unary = _silu_exact(unary)
        logits = unary @ unary_output + unary_output_bias[0]
        if previous_valid:
            context = encoded[0] @ context_weight.T + context_bias
            context = _silu_exact(context)
            shared_pair = context @ pair_context.T + pair_bias
            pair_values = pairs[0] @ pair_geometry + shared_pair[None, :]
            pair_values = _silu_exact(pair_values)
            logits = logits + pair_values @ pair_output + pair_output_bias[0]
        return logits.astype(np.float32, copy=False)

    def hazard(self, context):
        first_weight, first_bias, second_weight, second_bias, final_weight, final_bias = (
            self.hazard_weights
        )
        first = _silu_exact(context[0] @ first_weight.T + first_bias)
        second = _silu_exact(first @ second_weight.T + second_bias)
        return (second @ final_weight.T + final_bias).astype(np.float32, copy=False)

    def brake(self, context):
        (
            first_weight,
            first_bias,
            second_weight,
            second_bias,
            brake_weight,
            brake_bias,
            frequency_weight,
            frequency_bias,
        ) = self.brake_weights
        first = _silu_exact(context[0] @ first_weight.T + first_bias)
        encoded = _silu_exact(first @ second_weight.T + second_bias)
        parameters = encoded @ brake_weight.T
        head_index = np.arange(16) * 11
        log_duration = np.clip(
            parameters[head_index] + brake_bias[head_index],
            np.float32(1.3862943611198906),
            np.float32(5.2574953720277815),
        )
        duration = np.exp(log_duration).astype(np.float32, copy=False)
        coefficient_index = head_index[:, None] + 1 + np.arange(10)[None, :]
        coefficients = (
            np.float32(64.0) * (parameters[coefficient_index] + brake_bias[coefficient_index])
        ).astype(np.float32, copy=False)
        frequency = (encoded @ frequency_weight.T + frequency_bias).astype(
            np.float32, copy=False
        )
        return duration, coefficients.reshape(16, 5, 2), frequency

    def events(self, context):
        duration, coefficients, frequency = self.brake(context)
        return duration, coefficients, frequency, self.hazard(context)
