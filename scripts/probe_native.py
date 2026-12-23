#!/usr/bin/env python3
"""Binary-searches minimum safe stack thresholds on a linked Kotlin/Native test binary."""

import argparse
import os
import subprocess
import sys

THRESHOLDS_KB = [0, 4, 8, 16, 24, 32, 48, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256]
RESERVES_KB = [0, 4, 8, 16, 24, 32, 48, 64, 80, 96, 112, 128, 160, 192, 224, 256]
CONVERSION_CASES = [
    "array-eval",
    "array-indirect-cycle",
    "set-nested",
    "map-nested",
    "object-tojson-cycle",
    "binding-arg",
    "unhandled-rejection",
]
TEST_FILTER = "com.dokar.quickjs.StackThresholdProbeTest.probe"


def run_case(binary, simctl_udid, case_name, reserve_kb, threshold_kb, verbose=False):
    env = os.environ.copy()
    prefix = "SIMCTL_CHILD_" if simctl_udid else ""
    env[f"{prefix}QJS_PROBE_CASE"] = case_name
    env[f"{prefix}QJS_PROBE_RESERVE_KB"] = str(reserve_kb)
    env[f"{prefix}QJS_PROBE_THRESHOLD_KB"] = str(threshold_kb)
    if verbose:
        env[f"{prefix}QJS_PROBE_VERBOSE"] = "1"
    else:
        env.pop(f"{prefix}QJS_PROBE_VERBOSE", None)

    binary_abs = os.path.abspath(binary)
    cmd = (
        ["xcrun", "simctl", "spawn", simctl_udid, binary_abs, f"--ktest_filter={TEST_FILTER}"]
        if simctl_udid
        else [binary_abs, f"--ktest_filter={TEST_FILTER}"]
    )
    try:
        proc = subprocess.run(cmd, env=env, capture_output=True, text=True, timeout=10)
        return proc.returncode, proc.stdout, proc.stderr
    except subprocess.TimeoutExpired:
        return -999, "", ""


def fmt_result(code, stdout):
    if code == 0:
        return "OK"
    if code == -999:
        return "TIMEOUT"
    for line in stdout.splitlines():
        if line.startswith("PROBE_RESULT="):
            return line.split("=", 1)[1]
    return f"CRASH({code})"


def binary_search(values, runner):
    trace = []
    lo, hi = 0, len(values) - 1
    code, out, _ = runner(values[hi])
    trace.append(f"{values[hi]}:{fmt_result(code, out)}")
    if code != 0:
        return None, " ".join(trace)
    best = values[hi]
    hi -= 1
    while lo <= hi:
        mid = (lo + hi) // 2
        code, out, _ = runner(values[mid])
        trace.append(f"{values[mid]}:{fmt_result(code, out)}")
        if code == 0:
            best = values[mid]
            hi = mid - 1
        else:
            lo = mid + 1
    return best, " ".join(trace)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("binary")
    parser.add_argument("--label", default="native")
    parser.add_argument("--simctl-udid", default=None)
    args = parser.parse_args()

    print(f"=== Native Stack Threshold Probe ({args.label}) ===")
    _, _, diag_err = run_case(args.binary, args.simctl_udid, "array-eval", 128, 192, verbose=True)
    for line in diag_err.splitlines():
        if line.startswith("PROBE_"):
            print(line)

    min_pass = {}
    for reserve_kb in (0, 128):
        print(f"\n--- Conversion binary search (reserve={reserve_kb}KB, maxStackSize=10MB) ---")
        for case_name in CONVERSION_CASES:
            lowest_safe, trace = binary_search(
                THRESHOLDS_KB,
                lambda kb: run_case(args.binary, args.simctl_udid, case_name, reserve_kb, kb),
            )
            if reserve_kb == 0:
                min_pass[case_name] = lowest_safe
            safe_str = f"{lowest_safe}KB" if lowest_safe is not None else "NONE"
            print(f"{case_name:<22} minSafe={safe_str:<6} | {trace}")

    print("\n--- Pure JS recursion reserve binary search (threshold=0KB, maxStackSize=10MB) ---")
    js_lowest, js_trace = binary_search(
        RESERVES_KB,
        lambda kb: run_case(args.binary, args.simctl_udid, "js-recurse", kb, 0),
    )
    js_safe_str = f"{js_lowest}KB" if js_lowest is not None else "NONE"
    print(f"{'js-recurse':<22} minSafe={js_safe_str:<6} | {js_trace}")

    valid = [v for v in min_pass.values() if v is not None]
    worst = f"{max(valid)}KB" if valid else "NONE"
    print(f"\nSUMMARY_{args.label.upper()}_WORST_MIN_SAFE_KB={worst} JS_RECURSE_MIN_RESERVE_KB={js_safe_str}")


if __name__ == "__main__":
    sys.exit(main())
