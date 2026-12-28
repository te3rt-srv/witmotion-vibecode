# AGENTS.md

## Repo
Single-file Python desktop app: WTVB05 vibration acquisition/analysis over Modbus RTU (Witmotion sensor).
- Entrypoint: `main.py` → `main()` (PySide6 + pyqtgraph GUI). No package layout, no `__main__.py`, no tests, no CI, no lint/typecheck config.
- `tools/procesamientos_fo.py`: standalone signal-processing helpers (FFT, STFT, coherence, windowing) with numpy/scipy/matplotlib. **Not imported by `main.py`** — run it standalone.
- `mejoras.txt` is empty/untracked; ignore it. `.gitignore` only ignores `__pycache__`. `venv/` exists locally but is not committed.

## Run
```
.\venv\Scripts\python.exe main.py   # recommended: venv already has all deps installed
python -m pip install -r requirements.txt   # if recreating the env (pinned: PySide6 6.12.0, pyqtgraph 0.14.0, numpy 2.5.3, pyserial 3.5, scipy, matplotlib)
```
There is no test command, no `pytest`, no lint, no typecheck. Don't invent one.

## Hardware (real sensor)
- WTVB05-485 via RS485→USB adapter (CH340). Factory defaults: 9600 baud, Modbus address 0x50.
- Wiring (datasheet): red = VCC 5–36 V, yellow = A, green = B, black = GND.
- Connecting opens a real serial port: wrong port/baud/address raises a `SensorError` dialog. Pick the port from the UI's port list first.

## Test without hardware
- In the UI, choose port "Simulador (sin sensor)" → `SimulatedSensor`, no serial port opened.
- In code: `SIM_PORT = "__SIMULADOR__"`.

## Modes
- `poll`: continuous Modbus reads of AX/AY/AZ (0x34–0x36); real rate ≈ baud/190 Hz (≈50 Hz at 9600 baud).
- `fifo`: single burst of 1024 samples from internal buffer (0x2C) at internal SR (64 Hz–32 kHz). **Mutates the sensor:** unlock (0x69 = 0xB588), write SR (0x29), save (0x0000). Use deliberately on real hardware only.

## Gotchas
- GUI needs a display / Qt platform plugin. Running headless requires `QT_QPA_PLATFORM=offscreen`.
- Export buttons save CSV: `wtvb05_onda_<timestamp>.csv` and `wtvb05_espectro_<timestamp>.csv`.
- Don't add build/test/CI scaffolding unless the user asks — none exists in this repo.
