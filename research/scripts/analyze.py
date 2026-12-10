"""Compare measured note positions and velocities against Groove Pool models."""

import argparse
import json
import math
from pathlib import Path
from statistics import quantiles

if __package__:
    from . import groove_model
else:
    import groove_model


GRID_BEATS = groove_model.GRID_BEATS
base_offsets = groove_model.base_offsets
template_notes_by_step = groove_model.template_notes_by_step
interpolated_offset = groove_model.interpolated_offset
velocity_gain_offsets = groove_model.velocity_gain_offsets
groove_velocity = groove_model.groove_velocity


def notes_by_pitch(notes):
    by_pitch = {note["pitch"]: note for note in notes}
    if len(by_pitch) != len(notes):
        raise ValueError("Measurement notes must have distinct pitches")
    return by_pitch


def quantized_start(start, grid, amount):
    if amount and math.isclose((start / grid) % 1, 0.5, rel_tol=0, abs_tol=1e-6):
        raise ValueError("This comparison requires a unique nearest grid position")
    return groove_model.quantized_start(start, grid, amount)


def quantize_errors(measurement):
    settings = measurement["parameters"]
    if any(settings[key] != 0 for key in ("timing", "random", "velocity")):
        raise ValueError("This comparison requires Quantize on its own")
    grid = GRID_BEATS[settings["base"]]
    amount = settings["quantize"] / 100
    before = notes_by_pitch(measurement["before"]["notes"])
    after = notes_by_pitch(measurement["after"]["notes"])
    if before.keys() != after.keys():
        raise ValueError("Input and output pitches do not match")

    errors = {}
    for pitch, note in before.items():
        predicted = quantized_start(note["start_time"], grid, amount)
        errors[pitch] = after[pitch]["start_time"] - predicted
    return errors


def base_errors(measurement):
    settings = measurement["parameters"]
    if any(settings[key] != 0 for key in ("quantize", "random", "velocity")) or any(
        settings[key] != 100 for key in ("timing", "global_amount")
    ):
        raise ValueError("The Base comparison requires full Timing with Quantize, Random and Velocity off")
    return timing_errors(measurement)


def timing_errors(measurement):
    settings = measurement["parameters"]
    if settings["global_amount"] != 100 or any(settings[key] != 0 for key in ("random", "velocity")):
        raise ValueError("The Timing comparison requires Global Amount 100%, Random and Velocity off")
    grid = GRID_BEATS[settings["base"]]
    template = measurement["groove"]
    before = measurement["before"]
    if template["loop_start"] != 0 or before["loop_start"] != 0:
        raise ValueError("The Timing comparison requires zero-based loops")
    offsets, period = base_offsets(template, grid)
    quantize_amount = settings["quantize"] / 100
    timing_amount = settings["timing"] / 100
    input_notes = notes_by_pitch(before["notes"])
    output_notes = notes_by_pitch(measurement["after"]["notes"])
    if input_notes.keys() != output_notes.keys():
        raise ValueError("Input and output pitches do not match")

    errors = {}
    for pitch, note in input_notes.items():
        start = quantized_start(note["start_time"], grid, quantize_amount)
        predicted = start + timing_amount * interpolated_offset(start, grid, offsets, period)
        errors[pitch] = output_notes[pitch]["start_time"] - predicted
    return errors


def velocity_errors(measurement):
    settings = measurement["parameters"]
    if settings["global_amount"] != 100 or any(settings[key] != 0 for key in ("quantize", "timing", "random")):
        raise ValueError("The Velocity comparison requires Velocity on its own and Global Amount 100%")
    grid = GRID_BEATS[settings["base"]]
    template = measurement["groove"]
    before = measurement["before"]
    if template["loop_start"] != 0 or before["loop_start"] != 0:
        raise ValueError("The Velocity comparison requires zero-based loops")
    gain_offsets, period = velocity_gain_offsets(template, grid)
    amount = settings["velocity"] / 100
    input_notes = notes_by_pitch(before["notes"])
    output_notes = notes_by_pitch(measurement["after"]["notes"])
    if input_notes.keys() != output_notes.keys():
        raise ValueError("Input and output pitches do not match")

    errors = {}
    for pitch, note in input_notes.items():
        predicted = groove_velocity(note["velocity"], note["start_time"], grid, gain_offsets, period, amount)
        errors[pitch] = output_notes[pitch]["velocity"] - predicted
    return errors


def ordered_notes(measurement, key):
    return sorted(measurement[key]["notes"], key=lambda note: (note["pitch"], note["start_time"]))


def random_summary(measurement):
    settings = measurement["parameters"]
    if any(settings[key] != 0 for key in ("quantize", "timing", "velocity")):
        raise ValueError("The Random comparison requires Random on its own")

    before, after = ordered_notes(measurement, "before"), ordered_notes(measurement, "after")
    if len(before) != 256 or len(after) != 256:
        raise ValueError("The Random measurement requires 256 notes before and after Commit")
    same_pitch_gaps = [
        b["start_time"] - a["start_time"]
        for a, b in zip(before, before[1:]) if a["pitch"] == b["pitch"]
    ]
    limit = min(same_pitch_gaps, default=math.inf) / 2

    offsets = []
    onsets = {}
    for original, committed in zip(before, after, strict=True):
        start = original["start_time"]
        offset = committed["start_time"] - start
        if original["pitch"] != committed["pitch"] or abs(offset) >= limit:
            raise ValueError("Could not match the Random measurement notes by pitch and time")
        offsets.append(offset)
        onsets.setdefault(start, []).append(committed["start_time"])

    simultaneous = [group for group in onsets.values() if len(group) > 1]
    return {
        "notes": len(offsets),
        "min_offset": min(offsets),
        "max_offset": max(offsets),
        "p95_absolute": quantiles(map(abs, offsets), n=100, method="inclusive")[94],
        "shifted_notes": sum(offset != 0 for offset in offsets),
        "simultaneous_groups": len(simultaneous),
        "groups_with_distinct_offsets": sum(len(set(group)) > 1 for group in simultaneous),
    }


def random_model_p95(measurement):
    settings = measurement["parameters"]
    if settings["global_amount"] != 100:
        raise ValueError("The Random model comparison requires Global Amount 100%")
    grid = GRID_BEATS[settings["base"]]
    half_width = 0.293 * grid * settings["random"] / 100
    starts = (note["start_time"] for note in measurement["before"]["notes"])
    return groove_model.random_offset_p95(starts, grid, half_width)


def global_summary(measurement, random_reference):
    settings = measurement["parameters"]
    amount = settings["global_amount"] / 100
    template = measurement["groove"]
    model = groove_model.GrooveModel(template, settings, loop_start=measurement["before"]["loop_start"])
    random = min(1, settings["random"] / 100 * amount)

    velocity_errors_by_position = {"after_timing": [], "after_random": []}
    time_errors = []
    deterministic_notes = []
    phase_residuals = {}
    template_length = template["loop_end"] - template["loop_start"]
    pairs = zip(ordered_notes(measurement, "before"), ordered_notes(measurement, "after"), strict=True)
    for original, actual in pairs:
        if original["pitch"] != actual["pitch"]:
            raise ValueError("Input and output pitches do not match")
        timed = model.timed_start(original["start_time"])
        residual = actual["start_time"] - timed
        time_errors.append(abs(residual))
        deterministic_notes.append({**original, "start_time": timed})
        phase = original["start_time"] % template_length
        phase_residuals.setdefault(phase, []).append(abs(residual))
        for stage, position in (("after_timing", timed), ("after_random", actual["start_time"])):
            expected = model.velocity_at(original["velocity"], position)
            velocity_errors_by_position[stage].append(abs(actual["velocity"] - expected))

    summary = {
        "test_id": measurement["test_id"],
        "max_time_residual": max(time_errors),
        "max_velocity_error": {stage: max(errors) for stage, errors in velocity_errors_by_position.items()},
    }
    if settings["random"] == 0:
        return summary

    random_only = {
        **measurement,
        "parameters": {**settings, "quantize": 0, "timing": 0, "velocity": 0, "global_amount": 100, "random": 100},
        "before": {**measurement["before"], "notes": deterministic_notes},
    }
    residual_p95 = random_summary(random_only)["p95_absolute"]
    phase_factor = random_model_p95(random_only) / (0.95 * 0.293 * model.grid)
    half, full = random_reference
    if random <= 0.5:
        reference = 2 * random * half
    else:
        reference = half + (2 * random - 1) * (full - half)
    predicted = amount * reference * phase_factor * model.grid / GRID_BEATS["1/16"]
    summary.update(p95_random_residual=residual_p95, model_p95_random_residual=predicted)
    if settings["quantize"] or settings["timing"]:
        summary["p95_by_input_phase"] = {
            phase: quantiles(samples, n=100, method="inclusive")[94]
            for phase, samples in sorted(phase_residuals.items())
        }
    return summary


def replay_summary(measurement):
    before = ordered_notes(measurement, "before")
    after = ordered_notes(measurement, "after")
    pairs = list(zip(before, after, strict=True))
    if not pairs or any(original["pitch"] != actual["pitch"] for original, actual in pairs):
        raise ValueError("Input and output pitches do not match")
    model = groove_model.GrooveModel(
        measurement["groove"], measurement["parameters"], loop_start=measurement["before"]["loop_start"],
    )
    result = {"test_id": measurement["test_id"], "notes": len(pairs)}

    if not model.random_width:
        predictions = model.apply(before)
        time_error = max(abs(a["start_time"] - b["start_time"]) for a, b in zip(predictions, after, strict=True))
        velocity_error = max(abs(a["velocity"] - b["velocity"]) for a, b in zip(predictions, after, strict=True))
        result.update(max_time_error=time_error, max_velocity_error=velocity_error)
        return {**result, "passed": time_error <= 0.001 and velocity_error <= 1}

    timed = [model.timed_start(note["start_time"]) for note in before]
    residual_measurement = {
        **measurement,
        "parameters": {**measurement["parameters"], "quantize": 0, "timing": 0, "velocity": 0},
        "before": {"notes": [{**note, "start_time": start} for note, start in zip(before, timed, strict=True)]},
    }
    observed = random_summary(residual_measurement)["p95_absolute"]
    predicted = model.random_p95(timed)
    # Random produces different positions on each run. Use the measured final
    # positions to compare the Velocity stage independently of the random draw.
    velocity_error = max(
        abs(actual["velocity"] - model.velocity_at(original["velocity"], actual["start_time"]))
        for original, actual in pairs
    )
    result.update(p95_observed=observed, p95_predicted=predicted, max_velocity_error=velocity_error)

    if measurement["parameters"]["timing"]:
        groups = {}
        period = model.period * model.grid
        for (original, actual), start in zip(pairs, timed, strict=True):
            phase = (original["start_time"] - model.loop_start) % period
            groups.setdefault(phase, []).append((start, abs(actual["start_time"] - start)))
        phase_p95 = {}
        for phase, samples in sorted(groups.items()):
            if len(samples) < 2:
                continue
            measured = quantiles((error for _, error in samples), n=100, method="inclusive")[94]
            expected = model.random_p95(start for start, _ in samples)
            phase_p95[phase] = {
                "observed": measured,
                "predicted": expected,
                "within_10_percent": abs(expected - measured) <= 0.1 * measured,
            }
        result["phase_p95"] = phase_p95
    return {**result, "passed": abs(predicted - observed) <= 0.1 * observed and velocity_error <= 1}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("measurements", type=Path, nargs="+")
    models = {"quantize": quantize_errors, "base": base_errors, "timing": timing_errors, "velocity": velocity_errors}
    parser.add_argument("--mode", choices=(*models, "random", "global", "replay"), default="quantize")
    args = parser.parse_args()
    unit, tolerance = ("MIDI velocity units", 1) if args.mode == "velocity" else ("beats", 0.001)
    if args.mode == "global":
        data = Path(__file__).resolve().parent.parent / "data"
        references = [json.loads((data / name).read_text(encoding="utf-8")) for name in ("random_050.json", "random_100.json")]
        random_reference = [random_summary(reference)["p95_absolute"] for reference in references]
    replay_passed = True
    for path in args.measurements:
        measurement = json.loads(path.read_text(encoding="utf-8"))
        if args.mode == "replay":
            summary = replay_summary(measurement)
            print(json.dumps(summary))
            replay_passed = replay_passed and summary["passed"]
            continue
        if args.mode == "global":
            print(json.dumps(global_summary(measurement, random_reference)))
            continue
        if args.mode == "random":
            summary = random_summary(measurement)
            observed = summary["p95_absolute"]
            predicted = random_model_p95(measurement)
            print(json.dumps({"test_id": measurement["test_id"], **summary, "model_p95_absolute": predicted}))
            if abs(predicted - observed) > observed * 0.1:
                raise SystemExit(f"{path}: Random p95 differs by more than 10%")
            continue
        errors = models[args.mode](measurement)
        maximum = max(map(abs, errors.values()))
        print(f"{measurement['test_id']}: {len(errors)} notes, maximum error {maximum:.9f} {unit}")
        if maximum > tolerance:
            raise SystemExit(f"{path}: measurement exceeds the tolerance of {tolerance} {unit}")
    if not replay_passed:
        raise SystemExit("One or more measurements exceeded the reference model tolerances")


if __name__ == "__main__":
    main()
