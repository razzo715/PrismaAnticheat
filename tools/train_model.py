#!/usr/bin/env python3
"""
Trains the model of PrismaAC's "model" check and measures it the way the check uses it.

Usage:

    python3 train_model.py <folder> [<folder> ...] [options]
        trains on the recordings of the folders and writes model.yml (default: in the first folder)
    python3 train_model.py features <file.csv> [--model model.yml] [options]
        prints the blocks of one recording as the Java check sees them (used by the bench parity test)

Options:
    --out PATH            where to write model.yml
    --skip NAME           leave this file out (repeatable): e.g. a cheat recording where the cheat never aimed
    --falseFlagHours H    the config value: a false flag every H hours of combat (default 100)
    --halfLife S          the config value: half-life of the sum, in seconds (default 30)
    --maxBlock C          the config value: one block weighs at most +-C (default 3)
    --l2 L                L2 penalty of the regression (default 1.0)

Labels come from the file name:
    legit_*                       honest player: the ONLY honest data
    cheat*  (cheat_, cheat-v, cheat3, cheat_banco-)   cheat data
    banco-umano_*                 simulated humans of the bench: never trained on, only measured
    anything else (auto_*, ...)   skipped

How the check uses the model (AimModelCheck): rotations in combat, without a vehicle, with a magnitude
sqrt(dYaw^2 + dPitch^2) between 0.05 and 60 go into a block of 40. Leaving combat empties the block. Each
block gives log(p / (1 - p)) from the calibrated model; the check sums them with a decay and flags when the
sum reaches ln(1800 * falseFlagHours). Here the same blocks are rebuilt from the CSVs, so the numbers this
script prints are the ones the check would produce.

Measurement: leave-one-file-out. Each recording (each bench profile, with all its sessions) is judged by a
model trained without it, so the false flags and the detections printed are held-out numbers, not numbers
on the training data. model.yml is then trained on everything.

WARNING: the feature formulas below must stay IDENTICAL to
src/main/java/dev/prisma/ac/ml/FeatureExtractor.java, down to the order of the sums. The bench test
"modelParity" (bancoUnita) compares the two on the same rotations.

Only Python 3, no external library.
"""

import math
import os
import re
import struct
import sys
from operator import mul

WINDOW = 40
OVERLAP_STEP = 20
MIN_MAGNITUDE = 0.05
MAX_MAGNITUDE = 60.0
TICK_MS = 50
# 20 rotations a second, 40 per block: at most 1800 blocks in an hour of combat.
BLOCKS_PER_HOUR = 1800.0
FEATURE_NAMES = ["mean", "std", "cv", "iqr", "entropy",
                 "distinctRatio", "skewness", "kurtosis", "jiff3Std", "ratioCv"]


# ---------------------------------------------------------------- features (identical to FeatureExtractor)

def _f32(text):
    """The recorder prints Java floats: read them back as the same float, not as the nearest double."""
    return struct.unpack("f", struct.pack("f", float(text)))[0]


def _mean(xs):
    total = 0.0
    for x in xs:
        total += x
    return total / len(xs)


def _std(xs, m):
    total = 0.0
    for x in xs:
        d = x - m
        total += d * d
    return math.sqrt(total / len(xs))


def _iqr(xs):
    s = sorted(xs)
    n = len(s)
    return s[int(n * 0.75)] - s[int(n * 0.25)]


def _java_round(x):
    """Java Math.round(double): halves go up (Python's round() goes to even)."""
    floor = math.floor(x)
    return int(floor) + (1 if x - floor >= 0.5 else 0)


def _java_hash_order(keys):
    """The keys in the order a java.util.HashMap<Long, Integer> visits them, so the sums add in the same order."""
    capacity = 16
    while len(keys) > capacity * 0.75:
        capacity *= 2

    def bucket(key):
        h = (key ^ (key >> 32)) & 0xFFFFFFFF
        h ^= h >> 16
        return h & (capacity - 1)

    return [k for _, k in sorted(((bucket(k), i), k) for i, k in enumerate(keys))]


def _counts(xs):
    counts = {}
    for x in xs:
        key = _java_round(x * 1000.0)
        counts[key] = counts.get(key, 0) + 1
    return counts


def _entropy(xs):
    counts = _counts(xs)
    total = float(len(xs))
    result = 0.0
    for key in _java_hash_order(list(counts)):
        p = counts[key] / total
        result -= p * (math.log(p) / math.log(2.0))
    return result


def _distinct_ratio(xs):
    return len(_counts(xs)) / len(xs)


def _moment(xs, m, s, order):
    if s <= 0.0:
        return 0.0
    total = 0.0
    for x in xs:
        total += math.pow((x - m) / s, order)
    return total / len(xs)


def _jiff_std(xs, depth):
    current = list(xs)
    for _ in range(depth):
        current = [abs(abs(current[i]) - abs(current[i - 1])) for i in range(1, len(current))]
        if len(current) < 2:
            return 0.0
    return _std(current, _mean(current))


def _ratio_cv(xs):
    ratios = [xs[i] / xs[i - 1] for i in range(1, len(xs)) if xs[i - 1] > 1e-6]
    if len(ratios) < 2:
        return 0.0
    m = _mean(ratios)
    return _std(ratios, m) / m if m > 0.0 else 0.0


def extract(xs):
    if len(xs) < 4:
        return [0.0] * len(FEATURE_NAMES)
    m = _mean(xs)
    s = _std(xs, m)
    return [m, s, s / m if m > 0.0 else 0.0, _iqr(xs), _entropy(xs),
            _distinct_ratio(xs), _moment(xs, m, s, 3.0), _moment(xs, m, s, 4.0),
            _jiff_std(xs, 3), _ratio_cv(xs)]


# ---------------------------------------------------------------- recordings

class Recording:
    def __init__(self, path, kind, group):
        self.path = path
        self.name = os.path.basename(path)
        self.kind = kind          # "honest", "cheat" or "human" (bench, measured only)
        self.group = group        # files of the same group are held out together
        self.blocks = []          # (end_ms, features), step 40
        self.overlap = []         # (end_ms, features), step 20
        self.combat_ms = 0
        self.z = []               # held-out logit of each block
        self.z_overlap = []


def read_blocks(path, step=WINDOW):
    """The blocks the check would judge on this recording, as (end_ms, features), and the combat time in ms.

    Same order as AimModelCheck.onRotation: out of combat the block is emptied; a rotation in a vehicle is
    skipped without emptying it; then the magnitude filter. The time is one #AIM line (a client tick) per
    50 ms; the old recordings without #AIM count one rotation per 50 ms. The cinematic camera and the view
    turned by the server are not in the recordings, so they cannot be filtered here.
    """
    with open(path, encoding="utf-8", errors="replace") as handle:
        lines = handle.read().splitlines()
    has_aim = any(line.startswith("#AIM ") and line[5:6].isdigit() for line in lines)
    columns = None
    ticks = rows = 0
    vehicle_next = in_combat = False
    combat_ms = 0
    window = []
    blocks = []
    for line in lines:
        if line.startswith("#"):
            if line.startswith("#AIM ") and line[5:6].isdigit():
                ticks += 1
                if in_combat:
                    combat_ms += TICK_MS
            elif line.startswith("#VEHICLE ") and line[9:10].isdigit():
                # #VEHICLE comes right before the rotation row of the same tick.
                vehicle_next = True
            continue
        if line.startswith("tick,"):
            names = line.strip().split(",")
            columns = (names.index("deltaYaw"), names.index("deltaPitch"), names.index("inCombat"))
            continue
        if columns is None or not line.strip():
            continue
        parts = line.split(",")
        rows += 1
        vehicle, vehicle_next = vehicle_next, False
        in_combat = parts[columns[2]].strip().lower() == "true"
        if not has_aim and in_combat:
            combat_ms += TICK_MS
        if not in_combat:
            window.clear()
            continue
        if vehicle:
            continue
        try:
            dy = _f32(parts[columns[0]])
            dp = _f32(parts[columns[1]])
        except (IndexError, ValueError):
            continue
        magnitude = math.sqrt(dy * dy + dp * dp)
        if magnitude < MIN_MAGNITUDE or magnitude > MAX_MAGNITUDE:
            continue
        window.append(magnitude)
        if len(window) == WINDOW:
            end_ms = (ticks if has_aim else rows) * TICK_MS
            blocks.append((end_ms, extract(window)))
            if step >= WINDOW:
                window.clear()
            else:
                del window[:step]
    return blocks, combat_ms


def label_of(name):
    lower = name.lower()
    if lower.startswith("legit_"):
        return "honest"
    if lower.startswith("banco-umano_"):
        return "human"
    if lower.startswith("cheat"):
        return "cheat"
    return None


def group_of(name):
    # The sessions of one bench profile are held out together: they are the same simulated player.
    if name.lower().startswith(("cheat_banco-", "banco-umano_")):
        return re.sub(r"-s\d+\.csv$", "", name)
    return name


def load(folders, skip):
    recordings = []
    for folder in folders:
        for name in sorted(os.listdir(folder)):
            if not name.lower().endswith(".csv"):
                continue
            if name in skip:
                print(f"  skip {name}: left out with --skip")
                continue
            kind = label_of(name)
            if kind is None:
                print(f"  skip {name}: the name does not start with legit_, cheat or banco-umano_")
                continue
            rec = Recording(os.path.join(folder, name), kind, group_of(name))
            rec.blocks, rec.combat_ms = read_blocks(rec.path)
            rec.overlap, _ = read_blocks(rec.path, OVERLAP_STEP)
            recordings.append(rec)
    return recordings


# ---------------------------------------------------------------- logistic regression

def _sigmoid(z):
    return 1.0 / (1.0 + math.exp(-max(-30.0, min(30.0, z))))


def _solve(a, b):
    """Gaussian elimination with partial pivoting: a x = b."""
    n = len(b)
    m = [row[:] + [b[i]] for i, row in enumerate(a)]
    for c in range(n):
        p = max(range(c, n), key=lambda r: abs(m[r][c]))
        m[c], m[p] = m[p], m[c]
        if abs(m[c][c]) < 1e-300:
            continue
        for r in range(c + 1, n):
            f = m[r][c] / m[c][c]
            if f:
                row_r, row_c = m[r], m[c]
                for k in range(c, n + 1):
                    row_r[k] -= f * row_c[k]
    x = [0.0] * n
    for r in range(n - 1, -1, -1):
        s = m[r][n] - sum(m[r][k] * x[k] for k in range(r + 1, n))
        x[r] = s / m[r][r] if abs(m[r][r]) > 1e-300 else 0.0
    return x


def fit_logistic(rows, labels, sample_weights, l2):
    """Weighted logistic regression by Newton steps (IRLS), L2 on the weights but not on the bias."""
    x = [[1.0] + list(r) for r in rows]
    cols = [list(c) for c in zip(*x)]
    d = len(cols)
    beta = [0.0] * d
    for _ in range(100):
        p = [_sigmoid(sum(map(mul, beta, xi))) for xi in x]
        residual = [w * (pi - y) for w, pi, y in zip(sample_weights, p, labels)]
        curvature = [w * pi * (1.0 - pi) for w, pi in zip(sample_weights, p)]
        gradient = [sum(map(mul, residual, cols[a])) + (l2 * beta[a] if a else 0.0) for a in range(d)]
        hessian = [[0.0] * d for _ in range(d)]
        for a in range(d):
            ca = list(map(mul, curvature, cols[a]))
            for b in range(a, d):
                hessian[a][b] = hessian[b][a] = sum(map(mul, ca, cols[b]))
            hessian[a][a] += l2 if a else 1e-9
        step = _solve(hessian, gradient)
        beta = [bi - si for bi, si in zip(beta, step)]
        if max(abs(s) for s in step) < 1e-10:
            break
    return beta[0], beta[1:]


def balanced_weights(labels):
    n = len(labels)
    n1 = sum(labels)
    n0 = n - n1
    return [n / (2.0 * n1) if y else n / (2.0 * n0) for y in labels]


class Model:
    """bias + sum(w * (f - mean) / std): the same sum, in the same order, as AimModel.logit."""

    def __init__(self, bias, weights, means, stds):
        self.bias, self.weights, self.means, self.stds = bias, weights, means, stds

    def logit(self, features):
        total = self.bias
        for w, f, m, s in zip(self.weights, features, self.means, self.stds):
            total += w * ((f - m) / (1.0 if s <= 0.0 else s))
        return total


def train(features, labels, l2):
    cols = list(zip(*features))
    means = [_mean(c) for c in cols]
    stds = [_std(c, m) or 1.0 for c, m in zip(cols, means)]
    scaled = [[(v - m) / s for v, m, s in zip(row, means, stds)] for row in features]
    bias, weights = fit_logistic(scaled, labels, balanced_weights(labels), l2)
    return Model(bias, weights, means, stds)


def load_model(path):
    values = {"weights": [], "mean": [], "std": []}
    bias = 0.0
    current = None
    with open(path, encoding="utf-8") as handle:
        for raw in handle:
            line = raw.split("#", 1)[0].rstrip()
            if not line.strip():
                continue
            if line.startswith("  - ") and current in values:
                values[current].append(float(line[4:]))
                continue
            key, _, rest = line.partition(":")
            current = key.strip()
            if current == "bias":
                bias = float(rest)
    return Model(bias, values["weights"], values["mean"], values["std"])


# ---------------------------------------------------------------- what the check does with the blocks

def sprt(blocks, h, half_life_ms, cap, weight=1.0):
    """AimModelCheck's sum: S = max(0, S * 0.5^(dt / halfLife) + weight * clip(llr)), a flag at S >= h.

    blocks: (end_ms, llr). Returns the indices of the blocks that flag, the highest S reached and, for each
    block, S before any reset.
    """
    total = 0.0
    last = None
    flags = []
    trace = []
    highest = 0.0
    for i, (end_ms, llr) in enumerate(blocks):
        if last is not None:
            total *= math.pow(0.5, (end_ms - last) / half_life_ms)
        last = end_ms
        total = max(0.0, total + weight * max(-cap, min(cap, llr)))
        trace.append(total)
        highest = max(highest, total)
        if total >= h:
            flags.append(i)
            total = 0.0
    return flags, highest, trace


def old_buffer(probabilities, threshold, limit=4.0):
    """The old check: +1 per block above the threshold, -1 per block below, a flag above 4."""
    buffer = 0.0
    flags = []
    for i, p in enumerate(probabilities):
        if p > threshold:
            buffer = min(buffer + 1.0, limit * 3.0)
            if buffer > limit:
                buffer = 0.0
                flags.append(i)
        else:
            buffer = max(0.0, buffer - 1.0)
    return flags


def poisson_upper(k, confidence=0.95):
    """Upper bound of a Poisson rate after k events (k = 0 gives about 3)."""
    lo, hi = 0.0, 10.0 + 10.0 * k
    for _ in range(200):
        mid = (lo + hi) / 2.0
        term = math.exp(-mid)
        cdf = term
        for i in range(1, k + 1):
            term *= mid / i
            cdf += term
        if cdf > 1.0 - confidence:
            lo = mid
        else:
            hi = mid
    return hi


# ---------------------------------------------------------------- options

def parse_options(argv):
    options = {"out": None, "skip": set(), "model": None, "falseFlagHours": 100.0, "halfLife": 30.0,
               "maxBlock": 3.0, "l2": 1.0}
    positional = []
    i = 0
    while i < len(argv):
        arg = argv[i]
        if arg.startswith("--"):
            key = arg[2:]
            if key not in options or i + 1 >= len(argv):
                raise SystemExit(f"unknown option, or option without a value: {arg}")
            value = argv[i + 1]
            if key == "skip":
                options["skip"].add(value)
            elif key in ("out", "model"):
                options[key] = value
            else:
                options[key] = float(value)
            i += 2
        else:
            positional.append(arg)
            i += 1
    return positional, options


def threshold_h(options):
    return math.log(BLOCKS_PER_HOUR * options["falseFlagHours"])


# ---------------------------------------------------------------- features mode (bench parity test)

def features_mode(path, options):
    model = load_model(options["model"]) if options["model"] else None
    blocks, _ = read_blocks(path)
    trace = flags = None
    if model is not None:
        llrs = [(t, model.logit(f)) for t, f in blocks]
        flags, _, trace = sprt(llrs, threshold_h(options), options["halfLife"] * 1000.0, options["maxBlock"])
        flags = set(flags)
    for i, (end_ms, feats) in enumerate(blocks):
        out = [str(end_ms)] + [repr(v) for v in feats]
        if model is not None:
            out += [repr(model.logit(feats)), repr(trace[i]), "1" if i in flags else "0"]
        print(" ".join(out))
    return 0


# ---------------------------------------------------------------- training mode

def variant_of(rec):
    """cheat-v05-aim-linear-strafe_razzo1_20261119-164817.csv -> Aimbot linear; bench -> its profile."""
    name = rec.name.lower()
    match = re.match(r"cheat-v\d+-(aim|ka)-([a-z]+)-", name)
    if match:
        return f"{'Aimbot' if match.group(1) == 'aim' else 'KillAura'} {match.group(2)}"
    if name.startswith("cheat_banco-"):
        return "bench " + rec.group[len("cheat_banco-"):]
    return "cheat_* / cheat3 recordings"


def short(rec):
    return rec.name[:-4] if len(rec.name) <= 64 else rec.name[:60] + "..."


def median(xs):
    if not xs:
        return "-"
    s = sorted(xs)
    return f"{s[len(s) // 2]:g}"


def train_mode(folders, options):
    h = threshold_h(options)
    half_life_ms = options["halfLife"] * 1000.0
    cap = options["maxBlock"]
    print(f"Reading {', '.join(folders)}")
    recordings = load(folders, options["skip"])
    training = [r for r in recordings if r.kind in ("honest", "cheat") and r.blocks]
    humans = [r for r in recordings if r.kind == "human" and r.blocks]
    n_honest = sum(len(r.blocks) for r in training if r.kind == "honest")
    n_cheat = sum(len(r.blocks) for r in training if r.kind == "cheat")
    honest_hours = sum(r.combat_ms for r in training if r.kind == "honest") / 3.6e6
    print(f"\nBlocks of 40: {n_honest} honest ({honest_hours * 60:.1f} min of combat), {n_cheat} cheat")
    if n_honest < 50 or n_cheat < 50:
        print("At least 50 blocks per side are needed: record more.")
        return 1

    # Leave-one-file-out: every block gets the logit of a model that never saw its file.
    groups = sorted({r.group for r in training})
    print(f"Leave-one-file-out measurement: {len(groups)} groups (one file, or one bench profile with its sessions)")
    for done, group in enumerate(groups, 1):
        rest = [r for r in training if r.group != group]
        if not any(r.kind == "honest" for r in rest) or not any(r.kind == "cheat" for r in rest):
            continue
        feats = [f for r in rest for _, f in r.blocks]
        labels = [1 if r.kind == "cheat" else 0 for r in rest for _ in r.blocks]
        fold = train(feats, labels, options["l2"])
        for r in training:
            if r.group == group:
                r.z = [fold.logit(f) for _, f in r.blocks]
                r.z_overlap = [fold.logit(f) for _, f in r.overlap]
        if done % 10 == 0:
            print(f"  {done}/{len(groups)}")

    # Calibration (Platt) on the held-out logits, classes weighed the same: afterwards the logit is an
    # estimate of log(P(block | cheat) / P(block | honest)), which is what the sum of the check needs.
    held = [r for r in training if r.z]
    zs = [[z] for r in held for z in r.z]
    ys = [1 if r.kind == "cheat" else 0 for r in held for _ in r.z]
    platt_b, (platt_a,) = fit_logistic(zs, ys, balanced_weights(ys), 0.0)
    print(f"Calibration: llr = {platt_a:.4f} * z {platt_b:+.4f}")
    for r in held:
        r.llr = [platt_a * z + platt_b for z in r.z]
        r.llr_overlap = [platt_a * z + platt_b for z in r.z_overlap]

    honest_p = sorted(_sigmoid(v) for r in held if r.kind == "honest" for v in r.llr)
    old_threshold = min(0.999, max(0.5, honest_p[int(len(honest_p) * 0.99)]))

    print(f"\nSPRT threshold h = ln(1800 * {options['falseFlagHours']:g}) = {h:.3f}; half-life {options['halfLife']:g} s; "
          f"cap per block {cap:g}")
    print(f"Old buffer: threshold p > {old_threshold:.4f} (99th percentile of the held-out honest blocks), "
          f"a flag at 5 net blocks")

    for r in held:
        r.flags_old = old_buffer([_sigmoid(v) for v in r.llr], old_threshold)
        r.flags_sprt, r.max_sprt, _ = sprt([(t, v) for (t, _), v in zip(r.blocks, r.llr)], h, half_life_ms, cap)
        r.flags_ovl, r.max_ovl, _ = sprt([(t, v) for (t, _), v in zip(r.overlap, r.llr_overlap)],
                                         h, half_life_ms, cap, 0.5)

    print("\n=== HONEST (legit_*), judged by a model trained without their file ===")
    print(f"{'file':64} {'min':>5} {'blk':>4} {'p>.5':>5} {'old':>7} {'SPRT':>4} {'maxS':>5} {'ovl.':>5}")
    totals = [0, 0, 0]
    for r in held:
        if r.kind != "honest":
            continue
        above = sum(1 for v in r.llr if v > 0)
        totals[0] += len(r.flags_old)
        totals[1] += len(r.flags_sprt)
        totals[2] += len(r.flags_ovl)
        print(f"{short(r):64} {r.combat_ms / 60000:5.1f} {len(r.blocks):4d} {above:5d} {len(r.flags_old):7d} "
              f"{len(r.flags_sprt):4d} {r.max_sprt:5.1f} {len(r.flags_ovl):5d}")
    for label, k in (("old buffer", totals[0]), ("SPRT", totals[1]), ("SPRT, overlapping blocks", totals[2])):
        print(f"  {label:28} {k} false flags in {honest_hours:.2f} h = {k / honest_hours:.2f}/h "
              f"(95% upper bound: {poisson_upper(k) / honest_hours:.2f}/h)")
    max_honest = max(r.max_sprt for r in held if r.kind == "honest")
    max_honest_ovl = max(r.max_ovl for r in held if r.kind == "honest")
    print(f"  highest SPRT sum on an honest file: {max_honest:.2f}, overlapping {max_honest_ovl:.2f} (flag at {h:.2f})")

    print("\n=== CHEAT, judged by a model trained without their file (or profile) ===")
    print(f"{'file':64} {'blk':>4} {'p>.5':>5} {'old':>9} {'SPRT':>9} {'ovl.':>9}")
    variants = {}
    for r in held:
        if r.kind != "cheat":
            continue
        above = sum(1 for v in r.llr if v > 0)
        # A step-20 block i ends at rotation 40 + 20 i, i.e. after (i + 2) / 2 blocks of 40.
        old = f"{len(r.flags_old)}@{r.flags_old[0] + 1}" if r.flags_old else "0"
        new = f"{len(r.flags_sprt)}@{r.flags_sprt[0] + 1}" if r.flags_sprt else "0"
        ovl = f"{len(r.flags_ovl)}@{(r.flags_ovl[0] + 2) / 2:g}" if r.flags_ovl else "0"
        print(f"{short(r):64} {len(r.blocks):4d} {above:5d} {old:>9} {new:>9} {ovl:>9}")
        v = variants.setdefault(variant_of(r), [0, 0, 0, 0, [], [], []])
        v[0] += 1
        v[1] += 1 if r.flags_old else 0
        v[2] += 1 if r.flags_sprt else 0
        v[3] += 1 if r.flags_ovl else 0
        if r.flags_old:
            v[4].append(r.flags_old[0] + 1)
        if r.flags_sprt:
            v[5].append(r.flags_sprt[0] + 1)
        if r.flags_ovl:
            v[6].append((r.flags_ovl[0] + 2) / 2)
    print("  (n@k: n flags, the first after k blocks of 40)")

    print(f"\n{'variant':40} {'file':>4} {'old':>8} {'SPRT':>8} {'ovl.':>8}  blocks to the first flag (median)")
    for name in sorted(variants):
        n, old, new, ovl, b_old, b_new, b_ovl = variants[name]
        print(f"{name:40} {n:4d} {old:5d}/{n:<2d} {new:5d}/{n:<2d} {ovl:5d}/{n:<2d}  "
              f"old {median(b_old)}, SPRT {median(b_new)}, ovl. {median(b_ovl)}")
    real = [r for r in held if r.kind == "cheat" and not r.name.lower().startswith("cheat_banco-")]
    print(f"  recorded cheats: old {sum(1 for r in real if r.flags_old)}/{len(real)}, "
          f"SPRT {sum(1 for r in real if r.flags_sprt)}/{len(real)}, ovl. {sum(1 for r in real if r.flags_ovl)}/{len(real)}")

    # The final model: all the data, then the calibration folded into the weights, so that the logit
    # Java computes is already the llr of the block.
    feats = [f for r in training for _, f in r.blocks]
    labels = [1 if r.kind == "cheat" else 0 for r in training for _ in r.blocks]
    final = train(feats, labels, options["l2"])
    final.weights = [platt_a * w for w in final.weights]
    final.bias = platt_a * final.bias + platt_b

    if humans:
        print("\n=== SIMULATED BENCH HUMANS (never used for training), judged by the final model ===")
        print(f"{'profile':40} {'min':>5} {'blk':>5} {'p>.5':>5} {'SPRT':>4} {'maxS':>5} {'ovl.':>5}")
        by_group = {}
        for r in humans:
            llr = [final.logit(f) for _, f in r.blocks]
            flags, highest, _ = sprt([(t, v) for (t, _), v in zip(r.blocks, llr)], h, half_life_ms, cap)
            ovl, _, _ = sprt([(t, final.logit(f)) for t, f in r.overlap], h, half_life_ms, cap, 0.5)
            g = by_group.setdefault(r.group, [0, 0, 0, 0, 0.0, 0])
            g[0] += r.combat_ms
            g[1] += len(r.blocks)
            g[2] += sum(1 for v in llr if v > 0)
            g[3] += len(flags)
            g[4] = max(g[4], highest)
            g[5] += len(ovl)
        hours = sum(g[0] for g in by_group.values()) / 3.6e6
        for group in sorted(by_group):
            ms, blk, above, fl, highest, ovl = by_group[group]
            print(f"{group[len('banco-umano_'):]:40} {ms / 60000:5.1f} {blk:5d} {above:5d} {fl:4d} {highest:5.1f} {ovl:5d}")
        k = sum(g[3] for g in by_group.values())
        print(f"  SPRT: {k} flags in {hours:.2f} h = {k / hours:.2f}/h (95% upper bound: {poisson_upper(k) / hours:.2f}/h)")

    print("\nWeights of the final model (which feature decides):")
    for name, weight in sorted(zip(FEATURE_NAMES, final.weights), key=lambda p: -abs(p[1])):
        print(f"  {name:<14} {weight:+.4f}")

    out = options["out"] or os.path.join(folders[0], "model.yml")
    with open(out, "w", encoding="utf-8", newline="\n") as handle:
        handle.write("# Made by tools/train_model.py. Copy it into plugins/PrismaAC/ and run /prisma reload.\n")
        handle.write("# The weights are calibrated: the logit is already the log(p/(1-p)) the check adds up.\n")
        handle.write(f"# Leave-one-file-out measurement: honest {honest_hours * 60:.1f} min, SPRT false flags {totals[1]}, "
                     f"old buffer {totals[0]}.\n")
        handle.write(f"samples: {len(feats)}\n")
        handle.write(f"bias: {final.bias!r}\n")
        for key, values in (("weights", final.weights), ("mean", final.means), ("std", final.stds)):
            handle.write(f"{key}:\n")
            for value in values:
                handle.write(f"  - {value!r}\n")
    print(f"\nWrote {out}")
    return 0


def main(argv):
    positional, options = parse_options(argv)
    if not positional:
        print(__doc__)
        return 1
    if positional[0] == "features":
        if len(positional) != 2:
            print("usage: train_model.py features <file.csv> [--model model.yml]")
            return 1
        return features_mode(positional[1], options)
    return train_mode(positional, options)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
