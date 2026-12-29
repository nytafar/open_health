# Running Oura's on-device models on your synced data

The ring ships Oura's analysis as encrypted on-device PyTorch models. Once
decrypted locally (into the gitignored `notes/models/`), several of them run on
the signals we already sync into `oura.db`. This page indexes the runners and what
each can and can't do.

## Tools

| tool | model(s) | output | status |
| --- | --- | --- | --- |
| `oura sessions` / `tools/run_activity_model.py` | `automatic_activity_detection_3_1_15`, `3_1_12` or `3_1_11` | activity/workout segments + type label | ✅ runs |
| `tools/run_sleep_model.py` | `sleepstaging_2_6_0` (NSSA, the official app's stager) | DEEP/LIGHT/REM/WAKE hypnogram per ring bedtime + efficiency | ✅ runs (custom ops + classifier, see [sleep-staging.md](algorithms/sleep-staging.md)) |
| `tools/run_models.py bdi` | `sleepnet_bdi_0_4_0` | hypnogram + apnea/breathing-disturbance | ✅ runs |
| `tools/run_cva_model.py` | `cva_2_1_0` or `cva_1_3_0` | cardiovascular (vascular) age + pulse-wave velocity | ✅ runs (needs `cva_ppg` on — see [cva-cardiovascular-age.md](cva-cardiovascular-age.md)) |
| `tools/run_spo2.py` | (no model — Oura's calibration) | overnight SpO2 % | ✅ runs (see [spo2-calibration.md](spo2-calibration.md)) |
| `tools/run_models.py daily_medians` | `daily_medians_1_1_0` | HRV/HR/temp/MET daily medians | ⚠️ runs but needs **awake** HRV (ours is nocturnal) |
| `tools/inspect_models.py` | all | dump each model's `forward()` schema | helper |

The two sleep models cross-validate (close DEEP/LIGHT/REM/WAKE %); that agreement
also fixes the BDI stage-column order to `[AWAKE, LIGHT, REM, DEEP]`.

## Model versions

Oura renames the files with each release, so a runner lists the versions whose interface it
knows and uses the first one installed.

| Model | App 7.36 ships | Notes |
| --- | --- | --- |
| Activity | `3_1_12`, `3_1_15` | 3.1.15 replaces the three trailing scalars with one `global_settings` row `[1, 7]`; NaN means the model's own default. The runner reads the signature to pick the call. |
| Cardiovascular age | `1_3_0`, `2_1_5` | `1_3_0` takes 1500-sample segments at exactly 50 Hz, so it does not fit rings that sample faster (Ring 5, ~140 Hz). `2_1_5` takes 128-d embeddings from `ppg_foundation_1_0_4`, which the app downloads at runtime and the APK does not contain, so it cannot run here. |

The iOS and Android apps still load `3_1_11` and `2_1_0` by name.

## What's blocked, and why (data availability, not wiring)

Of the ~26 newest-version models, most are blocked on a signal we can't get:

- **raw PPG waveform** — `cva_2_1_0` was here until `cva_ppg` was enabled (now
  `cva_raw_ppg_data` 0x81 supplies it). Still blocked for `halite` (needs the same
  raw PPG wired) and `whr` (needs raw PPG + raw accel).
- **raw ACM / stepmotion gait** — `step_counter`, `steps_motion_decoder`,
  `awhr_imputation`, `awhr_profile_selector` (RData-gated; entitlement-locked).
- **bioZ + EDA sensors** — `atlas` (not in our event stream).
- **cloud-computed scores** — `stress_resilience`, `training_stress_score`.
- **cycle / pregnancy inputs** — `popsicle`, `pregnancy_biometrics`.
- **pipeline deps** (need another model's / cloud output first) — `cumulative_stress`,
  `cva_calibrator`, `stress_daytime_sensing`.

(The full per-model matrix lives in the local-only `notes/model-usage-map.md`.)

## Notes
- All runners read `oura.db` by default and reference `notes/models/` (both
  gitignored — no model weights or personal data are committed).
- The models are Oura's proprietary, decrypted artifacts; they are **not** included
  in the repo. You supply your own locally.
