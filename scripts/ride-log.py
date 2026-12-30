#!/usr/bin/env python3
"""Shows voice quality by distance from the ride logs of two phones.

Usage: python3 scripts/ride-log.py first.csv second.csv
"""
import csv
import math
import sys
from bisect import bisect_left
from collections import defaultdict

BUCKET_M = 10
MAX_GAP_MS = 2000  # Both positions must be from the same moment.


def read(path):
    with open(path, newline="") as file:
        rows = sorted(csv.DictReader(file), key=lambda row: int(row["gps_time_ms"]))
    if not rows:
        sys.exit(f"{path} has no rows. The phone had no GPS position or no connected rider.")
    return rows


def distance_m(a, b):
    lat1, lon1, lat2, lon2 = (math.radians(float(row[key])) for row in (a, b) for key in ("lat", "lon"))
    half = math.sin((lat2 - lat1) / 2) ** 2 + math.cos(lat1) * math.cos(lat2) * math.sin((lon2 - lon1) / 2) ** 2
    return 2 * 6_371_000 * math.asin(math.sqrt(half))


def nearest(rows, times, time):
    index = bisect_left(times, time)
    around = rows[max(0, index - 1):index + 1]
    best = min(around, key=lambda row: abs(int(row["gps_time_ms"]) - time))
    return best if abs(int(best["gps_time_ms"]) - time) <= MAX_GAP_MS else None


def compare(own, other):
    """Yields (band, distance, received, lost, jitter, round trip) for each second that `own` heard `other`."""
    times = [int(row["gps_time_ms"]) for row in other]
    peer = other[0]["rider"]
    before = None
    for row in (row for row in own if row["peer"] == peer):
        received, lost = int(row["received"]), int(row["lost"])
        previous, before = before, (received, lost)
        # The counters start again at zero after a rejoin.
        if previous is None or received < previous[0]:
            continue
        match = nearest(other, times, int(row["gps_time_ms"]))
        if match:
            band = "5 GHz" if int(row["frequency_mhz"]) > 4000 else "2.4 GHz"
            yield (band, distance_m(row, match), received - previous[0], max(0, lost - previous[1]),
                   float(row["jitter_ms"]), float(row["rtt_ms"]))


def summarize(first, second):
    buckets = defaultdict(list)
    for sample in [*compare(first, second), *compare(second, first)]:
        buckets[sample[0], int(sample[1] // BUCKET_M) * BUCKET_M].append(sample)
    for (band, start), samples in sorted(buckets.items()):
        received, lost = sum(s[2] for s in samples), sum(s[3] for s in samples)
        yield (band, start, len(samples), 100 * lost / max(1, received + lost),
               sum(s[4] for s in samples) / len(samples), sum(s[5] for s in samples) / len(samples))


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    lines = list(summarize(read(sys.argv[1]), read(sys.argv[2])))
    if not lines:
        sys.exit("The logs do not overlap. Use the logs of two phones from the same ride.")
    print(f"{'Band':8} {'Distance':>11} {'Seconds':>8} {'Lost':>7} {'Jitter':>9} {'Round trip':>11}")
    for band, start, seconds, loss, jitter, rtt in lines:
        print(f"{band:8} {f'{start}-{start + BUCKET_M} m':>11} {seconds:>8} {loss:>6.1f}% {jitter:>6.1f} ms {rtt:>8.1f} ms")
    print("Seconds without a connection have no row, so check the logs for gaps in time.")


if __name__ == "__main__":
    main()
