"""Pure Python reference for applying the measured Groove Pool model to MIDI notes."""

from collections import Counter
import math
from random import Random


GRID_BEATS = {"1/4": 1.0, "1/8": 0.5, "1/8T": 1 / 3, "1/16": 0.25, "1/16T": 1 / 6, "1/32": 0.125}

# Measured absolute P95 at Random 50% and 100% on the 1/16 grid, as
# fractions of one grid step. See data/random_050.json and random_100.json.
RANDOM_HALF_P95 = 0.12680106351981024
RANDOM_FULL_P95 = 0.27836408383283207


def nearest_step(start, grid):
    return math.ceil(start / grid - 0.5)


def quantized_start(start, grid, amount):
    if amount == 0:
        return start
    nearest = nearest_step(start, grid) * grid
    return start + (nearest - start) * amount


def template_notes_by_step(template, grid):
    loop_start = template.get("loop_start", 0.0)
    length = template["loop_end"] - loop_start
    if not math.isfinite(length) or length <= 0:
        raise ValueError("The template must have a positive finite loop length")
    period = round(length / grid)
    if period <= 0 or not math.isclose(period * grid, length, rel_tol=0, abs_tol=1e-6):
        raise ValueError("The template loop must contain a whole number of Base steps")

    notes_by_step = {}
    for note in sorted(template["notes"], key=lambda note: note["start_time"]):
        start = note["start_time"] - loop_start
        if not 0 <= start < length:
            continue
        step = nearest_step(start, grid)
        offset = start - step * grid
        phase = step % period
        # An equal distance keeps the earlier template note encountered first.
        if phase not in notes_by_step or abs(offset) < abs(notes_by_step[phase][0]):
            notes_by_step[phase] = offset, note
    return notes_by_step, period


def base_offsets(template, grid):
    notes_by_step, period = template_notes_by_step(template, grid)
    return {step: offset for step, (offset, _) in notes_by_step.items()}, period


def interpolated_offset(start, grid, offsets, period):
    grid_units = start / grid
    left = math.floor(grid_units)
    fraction = grid_units - left
    left_offset = offsets.get(left % period, 0.0)
    right_offset = offsets.get((left + 1) % period, 0.0)
    return (1 - fraction) * left_offset + fraction * right_offset


def velocity_gain_offsets(template, grid):
    notes_by_step, period = template_notes_by_step(template, grid)
    return gain_offsets_by_step(notes_by_step, period), period


def gain_offsets_by_step(notes_by_step, period):
    gain_offsets = {}
    gain_offset = 0.0
    for step in range(period):
        if step in notes_by_step:
            gain_offset = notes_by_step[step][1]["velocity"] / 127 - 1
        gain_offsets[step] = gain_offset
    return gain_offsets


def groove_velocity(velocity, position, grid, gain_offsets, period, amount):
    if amount == 0:
        return velocity
    gain = 1 + interpolated_offset(position, grid, gain_offsets, period)
    full_gain = gain if amount >= 0 else 1 - gain
    multiplier = 1 + abs(amount) * (full_gain - 1)
    return min(127, max(1, velocity * multiplier))


def random_weight(position, grid):
    phase = (position / grid) % 1
    return 2 * min(phase, 1 - phase) ** 2


def random_offset_p95(positions, grid, half_width):
    """Calculate the population P95 of absolute offsets without sampling."""
    weights = Counter(random_weight(position, grid) for position in positions)
    count = weights.total()
    if half_width == 0 or count == 0:
        return 0.0

    def absolute_cdf(value, weight):
        if weight == 0:
            return value
        # The weighted sum of two uniforms has a ramp and a plateau. Use
        # symmetry to compute the probability inside [-value, value].
        tail = (1 - value) / 2
        if tail <= weight:
            return 1 - tail ** 2 / (weight * (1 - weight))
        return 1 - (2 * tail - weight) / (1 - weight)

    lower, upper = 0.0, 1.0
    for _ in range(40):
        middle = (lower + upper) / 2
        probability = sum(n * absolute_cdf(middle, weight) for weight, n in weights.items()) / count
        if probability >= 0.95:
            upper = middle
        else:
            lower = middle
    return half_width * upper


def random_half_width(grid, random_amount, global_amount):
    effective = min(random_amount * global_amount, 1)
    if effective <= 0.5:
        p95 = 2 * effective * RANDOM_HALF_P95
    else:
        p95 = RANDOM_HALF_P95 + (2 * effective - 1) * (RANDOM_FULL_P95 - RANDOM_HALF_P95)
    return grid * global_amount * p95 / 0.95


def percentage(parameters, name, minimum=0, maximum=100):
    value = parameters[name]
    if not math.isfinite(value) or not minimum <= value <= maximum:
        raise ValueError(f"{name} must be between {minimum}% and {maximum}%")
    return value / 100


class GrooveModel:
    """Apply a template to MIDI note dictionaries in clip-relative beat time.

    The template contains loop_start, loop_end and notes, as in data/*.json.
    Parameters use Groove Pool percentages. Output preserves other note fields.
    """

    def __init__(self, template, parameters, *, loop_start=0.0):
        self.grid = GRID_BEATS[parameters["base"]]
        if not math.isfinite(loop_start):
            raise ValueError("The target loop start must be finite")
        self.loop_start = loop_start
        global_amount = percentage(parameters, "global_amount", maximum=130)
        self.quantize = percentage(parameters, "quantize")
        self.timing = percentage(parameters, "timing") * global_amount
        self.velocity = percentage(parameters, "velocity", minimum=-100) * global_amount
        self.random_width = random_half_width(self.grid, percentage(parameters, "random"), global_amount)

        notes_by_step, self.period = template_notes_by_step(template, self.grid)
        self.timing_offsets = {step: offset for step, (offset, _) in notes_by_step.items()}
        self.velocity_offsets = gain_offsets_by_step(notes_by_step, self.period)

    def timed_start(self, start):
        relative = start - self.loop_start
        quantized = quantized_start(relative, self.grid, self.quantize)
        offset = interpolated_offset(quantized, self.grid, self.timing_offsets, self.period)
        return self.loop_start + quantized + self.timing * offset

    def velocity_at(self, velocity, position):
        return groove_velocity(
            velocity, position - self.loop_start, self.grid, self.velocity_offsets, self.period, self.velocity,
        )

    def random_p95(self, timed_positions):
        relative = (position - self.loop_start for position in timed_positions)
        return random_offset_p95(relative, self.grid, self.random_width)

    def apply(self, notes, *, rng=None):
        """Apply Quantize, Timing, Random and Velocity, in that order."""
        if rng is None:
            rng = Random()
        result = []
        for note in notes:
            start = self.timed_start(note["start_time"])
            if self.random_width:
                weight = random_weight(start - self.loop_start, self.grid)
                first = rng.uniform(-self.random_width, self.random_width)
                second = rng.uniform(-self.random_width, self.random_width)
                start += (1 - weight) * first + weight * second
            result.append({**note, "start_time": start, "velocity": self.velocity_at(note["velocity"], start)})
        return result
