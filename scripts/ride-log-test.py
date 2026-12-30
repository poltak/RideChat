#!/usr/bin/env python3
"""Run with: python3 scripts/ride-log-test.py"""
import importlib.util
import pathlib

spec = importlib.util.spec_from_file_location("ride_log", pathlib.Path(__file__).with_name("ride-log.py"))
ride_log = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ride_log)


def row(time, rider, peer, lat, received, lost, frequency=5180):
    return dict(gps_time_ms=str(time), rider=rider, peer=peer, lat=str(lat), lon="0", frequency_mhz=str(frequency),
                received=str(received), lost=str(lost), jitter_ms="4", rtt_ms="20")


# One degree of latitude is about 111,195 m, so 0.0005 degrees is about 55.6 m.
near, far = 0.0, 0.0005
a = [row(1000, "a", "b", near, 50, 0), row(2000, "a", "b", near, 90, 10), row(3000, "a", "b", near, 5, 0),
     row(4000, "a", "c", near, 500, 500), row(60000, "a", "b", near, 100, 90)]
b = [row(1100, "b", "a", far, 50, 0), row(2100, "b", "a", far, 100, 0)]
result = list(ride_log.summarize(a, b))
# The reset at 3000, the other rider at 4000 and the unmatched time at 60000 do not count.
assert len(result) == 1, result
band, start, seconds, loss, jitter, rtt = result[0]
assert (band, start, seconds, jitter, rtt) == ("5 GHz", 50, 2, 4, 20), result
assert abs(loss - 10) < 0.01, result
print("ok")
