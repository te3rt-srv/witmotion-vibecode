#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
WTVB05 – Adquisición y análisis de vibración (Witmotion, Modbus RTU)

Dependencias:
    pip install PySide6 pyqtgraph numpy pyserial

El sensor WTVB05-485 se conecta por RS485 → adaptador USB (CH340, etc.).
Cableado RS485 (hoja de datos): rojo = VCC 5-36 V, amarillo = A, verde = B, negro = GND.
Valores de fábrica: 9600 baudios, dirección Modbus 0x50.

Modos de adquisición
--------------------
1. Consulta continua: lee los registros AX/AY/AZ (0x34-0x36) por Modbus a la
   frecuencia elegida. Permite ver la forma de onda en tiempo real. La
   frecuencia máxima real depende de los baudios del sensor (≈ baudios/190 Hz).
2. Ráfaga FIFO: lee el buffer interno de 1024 muestras (registro 0x2C) tomadas
   por el sensor a su frecuencia interna (registro SR 0x29: 64 Hz … 32 kHz).
   Es la única forma de analizar vibración de alta frecuencia.
"""
import sys
import time
import struct

import numpy as np
import serial
from serial.tools import list_ports

from PySide6.QtCore import QObject, QPointF, QRectF, QThread, Qt, Signal, Slot
from PySide6.QtWidgets import (
    QAbstractSpinBox, QApplication, QCheckBox, QComboBox, QDoubleSpinBox, QFileDialog, QFormLayout,
    QGroupBox, QHBoxLayout, QLabel, QMainWindow, QMessageBox, QProgressBar,
    QPushButton, QSpinBox, QSplitter, QTabWidget, QToolButton, QVBoxLayout, QWidget,
)

import pyqtgraph as pg

pg.setConfigOption("background", "w")
pg.setConfigOption("foreground", "k")

# --------------------------------------------------------------------------- #
# Constantes del sensor (hoja de datos WTVB05 V260519)
# --------------------------------------------------------------------------- #
REG_SAVE = 0x00
REG_SR = 0x29          # frecuencia de muestreo interna
REG_RAWFIFO = 0x2C     # FIFO de aceleración cruda (1024 muestras)
REG_AX = 0x34          # AX, AY, AZ = 0x34..0x36
REG_TEMP = 0x40
REG_KEY = 0x69
KEY_UNLOCK = 0xB588
ACC_SCALE = 16.0 / 32768.0     # g por LSB (rango ±16 g)
FIFO_SAMPLES = 1024

# (código SR, frecuencia de muestreo [Hz], texto)
SR_OPTIONS = [
    (0x00, 32000, "32 kHz  (128 Hz – 16 kHz)"),
    (0x01, 16000, "16 kHz  (64 Hz – 8 kHz)"),
    (0x02, 8000, "8 kHz  (32 Hz – 4 kHz)"),
    (0x03, 4000, "4 kHz  (16 Hz – 2 kHz)"),
    (0x04, 2000, "2 kHz  (8 Hz – 1 kHz)"),
    (0x05, 1000, "1 kHz  (4 Hz – 512 Hz)"),
    (0x06, 512, "512 Hz  (2 Hz – 256 Hz)"),
    (0x07, 256, "256 Hz  (1 Hz – 128 Hz)"),
    (0x08, 128, "128 Hz  (1 Hz – 64 Hz)"),
    (0x09, 64, "64 Hz  (0,1 Hz – 32 Hz)"),
]
POLL_RATES = [1, 2, 5, 10, 20, 50, 100, 200]       # Hz (el sensor entrega 1–200 Hz)
BAUDS = [4800, 9600, 19200, 38400, 57600, 115200, 230400]
SIM_PORT = "__SIMULADOR__"
LIVE_WINDOW_S = 10.0                                # ventana visible en tiempo real
AXIS_COLORS = ["#d62728", "#2ca02c", "#1f77b4"]     # X, Y, Z


# --------------------------------------------------------------------------- #
# Modbus RTU
# --------------------------------------------------------------------------- #
class SensorError(Exception):
    pass


class Aborted(Exception):
    pass


def _make_crc_table():
    table = []
    for i in range(256):
        c = i
        for _ in range(8):
            c = (c >> 1) ^ 0xA001 if c & 1 else c >> 1
        table.append(c)
    return table


_CRC_TABLE = _make_crc_table()


def crc16(data: bytes) -> int:
    crc = 0xFFFF
    for b in data:
        crc = (crc >> 8) ^ _CRC_TABLE[(crc ^ b) & 0xFF]
    return crc


def build_frame(addr: int, func: int, reg: int, value: int) -> bytes:
    body = struct.pack(">BBHH", addr, func, reg, value)
    return body + struct.pack("<H", crc16(body))     # CRC: byte bajo primero


class ModbusSensor:
    """Acceso al WTVB05 por Modbus RTU sobre un puerto serie."""

    def __init__(self, port: str, baud: int, address: int):
        self.address = address
        self.baud = baud
        try:
            self.ser = serial.Serial(
                port, baud, bytesize=serial.EIGHTBITS, parity=serial.PARITY_NONE,
                stopbits=serial.STOPBITS_ONE, timeout=0.3, write_timeout=1.0)
        except (serial.SerialException, OSError) as e:
            raise SensorError(f"No se pudo abrir {port}: {e}")

    def close(self):
        try:
            self.ser.close()
        except Exception:
            pass

    # -- bajo nivel --------------------------------------------------------- #
    def _txrx(self, req: bytes, expected: int) -> bytes:
        try:
            self.ser.reset_input_buffer()
            self.ser.write(req)
            return self.ser.read(expected)
        except (serial.SerialException, OSError) as e:
            raise SensorError(f"Error del puerto serie: {e}")

    def _check(self, resp: bytes, expected: int, func: int):
        if not resp:
            raise SensorError("Sin respuesta del sensor (revisa puerto, baudios, "
                              "dirección Modbus y cableado A/B).")
        if len(resp) >= 3 and resp[1] == (func | 0x80):
            raise SensorError(f"El sensor devolvió excepción Modbus 0x{resp[2]:02X}.")
        if len(resp) < expected:
            raise SensorError(f"Respuesta incompleta ({len(resp)}/{expected} bytes).")
        if resp[0] != self.address or resp[1] != func:
            raise SensorError(f"Respuesta inesperada: {resp.hex(' ')}")
        if crc16(resp[:-2]) != (resp[-2] | (resp[-1] << 8)):
            raise SensorError("CRC incorrecto en la respuesta.")

    # -- registros ---------------------------------------------------------- #
    def read_registers(self, reg: int, count: int):
        req = build_frame(self.address, 0x03, reg, count)
        expected = 5 + 2 * count
        resp = self._txrx(req, expected)
        self._check(resp, expected, 0x03)
        if resp[2] != 2 * count:
            raise SensorError(f"Longitud de datos inesperada: {resp[2]}")
        return list(struct.unpack(">" + "h" * count, resp[3:3 + 2 * count]))

    def write_register(self, reg: int, value: int):
        req = build_frame(self.address, 0x06, reg, value)
        resp = self._txrx(req, 8)
        self._check(resp, 8, 0x06)

    # -- funciones de alto nivel ------------------------------------------- #
    def read_acc(self):
        ax, ay, az = self.read_registers(REG_AX, 3)
        return ax * ACC_SCALE, ay * ACC_SCALE, az * ACC_SCALE

    def read_temperature(self) -> float:
        return self.read_registers(REG_TEMP, 1)[0] / 100.0

    def ensure_sampling_code(self, code: int) -> bool:
        """Configura SR si es distinto del actual (desbloqueo → escritura → guardar)."""
        try:
            if (self.read_registers(REG_SR, 1)[0] & 0x0F) == code:
                return False
        except SensorError:
            pass
        self.write_register(REG_KEY, KEY_UNLOCK)     # válido durante 10 s
        self.write_register(REG_SR, code)
        self.write_register(REG_SAVE, 0x0000)
        time.sleep(0.3)
        return True

    def _drain(self, max_s: float = 12.0):
        """Descarta bytes pendientes (p. ej. restos de una trama FIFO anterior)."""
        old = self.ser.timeout
        self.ser.timeout = 0.15
        try:
            t_end = time.monotonic() + max_s
            while time.monotonic() < t_end:
                if not self.ser.read(max(1, self.ser.in_waiting)):
                    break
        except (serial.SerialException, OSError) as e:
            raise SensorError(f"Error del puerto serie: {e}")
        finally:
            self.ser.timeout = old

    def read_fifo(self, fs: float, should_stop):
        """Devuelve un array (1024, 3) en g con el buffer FIFO de aceleración cruda.

        Envía el comando una sola vez y procesa el flujo de bytes recibido:
        - Trama "no listo" (50 03 01 XX XX CRC CRC): espera y vuelve a pedir.
        - Trama de datos (50 03 00 + 6144 bytes + CRC): se acumula hasta completarla.
        Nunca descarta bytes mientras la trama está llegando, y se re-sincroniza
        buscando la cabecera <dirección> 03.
        """
        n = FIFO_SAMPLES
        total = 3 + n * 6 + 2
        capture = n / fs
        sig = bytes([self.address, 0x03])
        req = build_frame(self.address, 0x03, REG_RAWFIFO, 1)
        t_start = time.monotonic()
        t_limit = t_start + capture * 3 + total * 10 / self.baud * 2 + 5.0
        idle_limit = max(1.5, capture * 1.5) + 0.5      # tiempo máx. sin bytes nuevos
        self._drain()
        old_timeout = self.ser.timeout
        self.ser.timeout = 0.02
        buf = bytearray()
        total_rx, first = 0, b""

        def diag(msg):
            return (f"{msg} (recibidos {total_rx} bytes en {time.monotonic() - t_start:.2f} s, "
                    f"{self.baud} baud, fs={fs:g} Hz; primeros bytes: {first.hex(' ')})")

        try:
            self.ser.write(req)
            last_rx = time.monotonic()
            resend_at = last_rx + capture * 1.5 + 1.0
            while True:
                if should_stop():
                    raise Aborted()
                now = time.monotonic()
                if now > t_limit:
                    raise SensorError(diag("Tiempo agotado esperando el FIFO"))
                chunk = self.ser.read(max(1, self.ser.in_waiting))
                if chunk:
                    buf += chunk
                    total_rx += len(chunk)
                    last_rx = now
                    if not first:
                        first = bytes(chunk[:8])
                # Sincronizar con la cabecera
                i = buf.find(sig)
                if i < 0:
                    del buf[:max(0, len(buf) - 1)]
                elif i > 0:
                    del buf[:i]
                if i >= 0 and len(buf) >= 3:
                    if buf[2] == 0x01:                     # "no listo"
                        if len(buf) >= 7:
                            del buf[:7]
                            resend_at = now + max(capture / 4, 0.05)
                    elif len(buf) >= total:
                        frame = bytes(buf[:total])
                        if crc16(frame[:-2]) != (frame[-2] | (frame[-1] << 8)):
                            raise SensorError(diag("CRC incorrecto en datos FIFO"))
                        raw = np.frombuffer(frame[3:-2], dtype=">i2").reshape(-1, 3)
                        return raw.astype(np.float64) * ACC_SCALE
                if not buf and now >= resend_at:
                    self.ser.write(req)
                    resend_at = now + capture * 1.5 + 1.0
                    last_rx = now
                elif buf and now - last_rx > idle_limit:
                    raise SensorError(diag(f"Datos FIFO incompletos ({len(buf)}/{total} bytes de la trama)"))
        except (serial.SerialException, OSError) as e:
            raise SensorError(f"Error del puerto serie: {e}")
        finally:
            self.ser.timeout = old_timeout


class SimulatedSensor:
    """Sensor falso para probar la interfaz sin hardware."""
    baud = 230400

    def __init__(self):
        self.t0 = time.perf_counter()
        self.rng = np.random.default_rng()

    def close(self):
        pass

    def _signal(self, t):
        comps = [(7.0, 0.30), (18.0, 0.10), (33.0, 0.05), (150.0, 0.04), (600.0, 0.02)]
        scale, offset, phase = [1.0, 0.5, 0.8], [0.02, 0.01, -1.0], [0.0, 0.7, 1.4]
        out = np.empty((len(t), 3))
        for k in range(3):
            s = sum(a * np.sin(2 * np.pi * f * t + phase[k] + i) for i, (f, a) in enumerate(comps))
            out[:, k] = offset[k] + scale[k] * s + self.rng.normal(0, 0.003, len(t))
        return np.round(out / ACC_SCALE) * ACC_SCALE

    def read_acc(self):
        time.sleep(0.001)
        a = self._signal(np.array([time.perf_counter() - self.t0]))[0]
        return float(a[0]), float(a[1]), float(a[2])

    def read_temperature(self):
        return 30.0 + float(self.rng.normal(0, 0.05))

    def ensure_sampling_code(self, code):
        return False

    def read_fifo(self, fs, should_stop):
        t_end = time.monotonic() + FIFO_SAMPLES / fs
        while time.monotonic() < t_end:
            if should_stop():
                raise Aborted()
            time.sleep(0.005)
        return self._signal(np.arange(FIFO_SAMPLES) / fs)


# --------------------------------------------------------------------------- #
# Hilo de adquisición
# --------------------------------------------------------------------------- #
class AcquisitionWorker(QObject):
    chunk = Signal(object)      # ndarray (n, 4): t, ax, ay, az
    progress = Signal(float)    # segundos transcurridos
    failed = Signal(str)
    done = Signal(str)

    def __init__(self, sensor, mode, fs, duration, realtime, sr_code=None):
        super().__init__()
        self.sensor, self.mode, self.fs = sensor, mode, fs
        self.duration, self.realtime, self.sr_code = duration, realtime, sr_code
        self._stop = False

    def stop(self):
        self._stop = True

    @Slot()
    def run(self):
        msg = ""
        try:
            msg = self._run_poll() if self.mode == "poll" else self._run_fifo()
        except Aborted:
            msg = "Medición detenida."
        except SensorError as e:
            self.failed.emit(str(e))
        except Exception as e:  # noqa: BLE001
            self.failed.emit(f"Error inesperado: {e!r}")
        finally:
            self.done.emit(msg)

    def _wait_until(self, t):
        while not self._stop:
            rem = t - time.perf_counter()
            if rem <= 0:
                return
            if rem > 0.003:
                time.sleep(min(rem - 0.002, 0.05))

    def _run_poll(self):
        period = 1.0 / self.fs
        emit_every = 0.05 if self.realtime else 0.5
        rows, lost, consec = [], 0, 0
        t0 = time.perf_counter()
        next_t, last_emit, last_prog = t0, t0, t0
        try:
            while not self._stop:
                if next_t - t0 >= self.duration - 0.5 * period:
                    break
                self._wait_until(next_t)
                if self._stop:
                    break
                ts = time.perf_counter()
                try:
                    ax, ay, az = self.sensor.read_acc()
                    consec = 0
                except SensorError as e:
                    lost += 1
                    consec += 1
                    if consec >= 10:
                        raise SensorError(f"Se perdió la comunicación con el sensor: {e}")
                    next_t = max(next_t + period, time.perf_counter())
                    continue
                tr = time.perf_counter()
                rows.append((0.5 * (ts + tr) - t0, ax, ay, az))
                next_t = max(next_t + period, tr)       # sin ráfagas de recuperación
                if tr - last_emit >= emit_every:
                    self.chunk.emit(np.array(rows))
                    rows, last_emit = [], tr
                if tr - last_prog >= 0.1:
                    self.progress.emit(tr - t0)
                    last_prog = tr
        finally:
            if rows:
                self.chunk.emit(np.array(rows))
        parts = []
        if self._stop:
            parts.append("Medición detenida por el usuario")
        if lost:
            parts.append(f"{lost} lecturas fallidas")
        return ". ".join(parts)

    def _run_fifo(self):
        self.sensor.ensure_sampling_code(self.sr_code)
        errors = []
        for attempt in range(3):
            try:
                data = self.sensor.read_fifo(self.fs, lambda: self._stop)
                break
            except SensorError as e:
                errors.append(f"Intento {attempt + 1}: {e}")
        else:
            raise SensorError("\n".join(errors))
        t = np.arange(len(data)) / self.fs
        self.chunk.emit(np.column_stack([t, data]))
        return ""


# --------------------------------------------------------------------------- #
# Utilidades de análisis
# --------------------------------------------------------------------------- #
class GrowBuffer:
    def __init__(self, cols=4, cap=4096):
        self.data = np.empty((cap, cols))
        self.n = 0

    def clear(self):
        self.n = 0

    def append(self, chunk):
        m = len(chunk)
        if self.n + m > len(self.data):
            nd = np.empty((max(len(self.data) * 2, self.n + m), self.data.shape[1]))
            nd[:self.n] = self.data[:self.n]
            self.data = nd
        self.data[self.n:self.n + m] = chunk
        self.n += m

    @property
    def view(self):
        return self.data[:self.n]


def make_window(name: str, n: int):
    if name == "Rectangular":
        return np.ones(n)
    m = n + 1                                  # ventana periódica
    fn = {"Hann": np.hanning, "Hamming": np.hamming, "Blackman": np.blackman}[name]
    return fn(m)[:-1]


def compute_spectrum(x, fs, window, remove_dc):
    """Espectro de amplitud de un lado (la amplitud de una senoidal sale en su unidad, g)."""
    x = np.asarray(x, float)
    if remove_dc:
        x = x - x.mean()
    n = len(x)
    w = make_window(window, n)
    amp = np.abs(np.fft.rfft(x * w)) * 2.0 / np.sum(w)
    amp[0] /= 2.0
    if n % 2 == 0:
        amp[-1] /= 2.0
    return np.fft.rfftfreq(n, 1.0 / fs), amp


# --------------------------------------------------------------------------- #
# Visor genérico de datos (x, y) con zoom por arrastre y cursores
# --------------------------------------------------------------------------- #
class ZoomViewBox(pg.ViewBox):
    """ViewBox con zoom por selección de rango.

    Arrastrar con el botón izquierdo (según `left_mode`) desde un punto hasta otro
    deja la vista exactamente entre los valores recorridos por el mouse:
        'pan' = mover, 'x' = rango horizontal, 'y' = rango vertical, 'xy' = caja.
    Siempre disponibles: arrastrar sobre el eje inferior (rango horizontal) o sobre
    el eje izquierdo (rango vertical); botón derecho = caja XY; botón central = mover;
    rueda = zoom.
    """

    MIN_PIXELS = 5            # arrastres más cortos se ignoran (evita zoom accidental)

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.left_mode = "pan"

    def mouseDragEvent(self, ev, axis=None):
        btn = ev.button()
        mode = None
        if btn == Qt.LeftButton:
            mode = {0: "x", 1: "y"}.get(axis, self.left_mode)
        elif btn == Qt.RightButton:
            mode = {0: "x", 1: "y"}.get(axis, "xy")
        if mode is None or mode == "pan":
            super().mouseDragEvent(ev, axis)
            return
        ev.accept()
        w, h = self.width(), self.height()
        p0 = self.mapFromScene(ev.buttonDownScenePos(btn))     # píxeles dentro del ViewBox
        p1 = self.mapFromScene(ev.scenePos())
        x0, x1 = (min(max(p.x(), 0.0), w) for p in (p0, p1))
        y0, y1 = (min(max(p.y(), 0.0), h) for p in (p0, p1))
        zx, zy = mode in ("x", "xy"), mode in ("y", "xy")
        a = QPointF(x0 if zx else 0.0, y0 if zy else 0.0)
        b = QPointF(x1 if zx else w, y1 if zy else h)
        if not ev.isFinish():
            self.updateScaleBox(a, b)                           # banda de selección
            return
        self.rbScaleBox.hide()
        if (zx and abs(x1 - x0) < self.MIN_PIXELS) or (zy and abs(y1 - y0) < self.MIN_PIXELS):
            return
        r = self.childGroup.mapRectFromParent(QRectF(a, b).normalized()).normalized()
        if zx:
            self.setXRange(r.left(), r.right(), padding=0)
        if zy:
            self.setYRange(r.top(), r.bottom(), padding=0)
        self.sigRangeChangedManually.emit(self.state["mouseEnabled"])


CURSOR_HARMONICS = "harmonics"
CURSOR_SIDEBANDS = "sidebands"


class PlotViewer(QWidget):
    """Visor reutilizable para datos que se guardan en dos arrays (x, y).

    Sirve para formas de onda, espectros, histogramas, etc. Admite varias curvas.
    Se asume que cada `x` está ordenado de forma creciente (si no, funciona igual
    pero el ajuste de cursores es más lento).

    Uso básico::

        v = PlotViewer(x_label="Frecuencia", x_units="Hz", y_label="Amplitud", y_units="g")
        i = v.add_curve("X", "#d62728")
        v.set_curve_data(i, f, amp)
        v.set_cursors_enabled(True)            # cursores (opcional)

    Zoom: arrastra de un punto a otro y el gráfico queda entre esos valores
    (botones Zoom X / Zoom Y / Zoom XY; sobre los ejes, solo ese eje; botón
    derecho = caja). «Zoom por defecto» restaura la vista automática.

    Cursores (dos modos):
      - Armónicos: N líneas en múltiplos enteros de la primera (f, 2f, 3f, ...).
      - Bandas laterales: una línea central y N líneas a cada lado, equidistantes.
    Se activan/desactivan con la casilla «Cursores»; se colocan con un clic o
    arrastrando una línea, y se adhieren al dato más cercano considerando ambos
    ejes. Arrastrar una línea que no es la primera/central cambia el múltiplo base
    (armónicos) o el espaciado (bandas laterales).
    """

    cursorsChanged = Signal()

    def __init__(self, x_label="", x_units="", y_label="", y_units="",
                 legend=False, compact=False, parent=None):
        super().__init__(parent)
        self._xu, self._yu = x_units, y_units
        self._legend = legend
        self._curves = []                  # dicts: name, color, item, x, y, sorted
        self._cursor_enabled = False
        self._cursor_mode = CURSOR_HARMONICS
        self._pos = {CURSOR_HARMONICS: None, CURSOR_SIDEBANDS: None}   # 1ª línea / línea central
        self._counts = {CURSOR_HARMONICS: 5, CURSOR_SIDEBANDS: 2}
        self._spacing = None               # espaciado de bandas laterales
        self._cursor_active = 0
        self._cursor_lines = []
        self._line_mults = []
        self._lines_key = None
        self._mouse_view = None
        self._updating = False

        self.vb = ZoomViewBox()
        self.pw = pg.PlotWidget(viewBox=self.vb, enableMenu=False)
        self.plot = self.pw.getPlotItem()
        self.plot.showGrid(x=True, y=True, alpha=0.3)
        for ax in ("left", "bottom"):
            self.plot.getAxis(ax).enableAutoSIPrefix(False)
        self.vb.setAutoVisible(y=True)       # el autoescalado Y usa solo lo visible en X
        if legend:
            self.plot.addLegend()

        self._markers = pg.ScatterPlotItem(size=9, pen=pg.mkPen("k", width=1.5),
                                           brush=pg.mkBrush("w"))
        self._markers.setZValue(11)
        self.plot.addItem(self._markers, ignoreBounds=True)

        self._build_toolbar(compact)
        self.set_labels(x_label, x_units, y_label, y_units)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(2)
        lay.addWidget(self.toolbar)
        lay.addWidget(self.cursor_bar)
        lay.addWidget(self.pw, 1)
        lay.addWidget(self.lbl_readout)

        scene = self.pw.scene()
        scene.sigMouseMoved.connect(self._on_mouse_moved)
        scene.sigMouseClicked.connect(self._on_clicked)

    # ----------------------------------------------------------------- UI --- #
    def _build_toolbar(self, compact):
        self.toolbar = QWidget()
        h = QHBoxLayout(self.toolbar)
        h.setContentsMargins(0, 0, 0, 0)
        h.setSpacing(2 if compact else 4)
        extra = ("\nTambién: arrastrar sobre un eje = zoom solo de ese eje; botón derecho = "
                 "caja de zoom; botón central = mover; rueda = zoom.")
        tips = {
            "pan": "Arrastrar con el botón izquierdo mueve la gráfica",
            "x": "Arrastrar de un punto a otro: la gráfica queda entre esos valores "
                 "horizontales (el eje vertical se reajusta solo)",
            "y": "Arrastrar de un punto a otro: la gráfica queda entre esos valores verticales",
            "xy": "Arrastrar una caja: la gráfica queda entre los valores horizontales y "
                  "verticales recorridos",
        }
        self._mode_buttons = {}
        for key, text in (("pan", "Mover"), ("x", "Zoom X"), ("y", "Zoom Y"), ("xy", "Zoom XY")):
            b = QToolButton()
            b.setText(text)
            b.setCheckable(True)
            b.setAutoExclusive(True)
            b.setToolTip(tips[key] + extra)
            b.clicked.connect(lambda _=False, k=key: self.set_drag_mode(k))
            h.addWidget(b)
            self._mode_buttons[key] = b
        self._mode_buttons["pan"].setChecked(True)
        self.btn_reset = QToolButton()
        self.btn_reset.setText("Zoom por defecto")
        self.btn_reset.setToolTip("Restaura el zoom automático (se ve todo el gráfico)")
        self.btn_reset.clicked.connect(self.reset_view)
        h.addWidget(self.btn_reset)
        h.addSpacing(10)
        self.chk_cursor = QCheckBox("Cursores")
        self.chk_cursor.setToolTip("Activa cursores verticales (clic o arrastre para moverlos)")
        self.chk_cursor.toggled.connect(self.set_cursors_enabled)
        h.addWidget(self.chk_cursor)
        h.addStretch(1)

        self.cursor_bar = QWidget()
        c = QHBoxLayout(self.cursor_bar)
        c.setContentsMargins(0, 0, 0, 0)
        c.setSpacing(3)
        self.cb_cmode = QComboBox()
        self.cb_cmode.addItem("Armónicos", CURSOR_HARMONICS)
        self.cb_cmode.addItem("Bandas laterales", CURSOR_SIDEBANDS)
        self.cb_cmode.setToolTip("Armónicos: N múltiplos enteros del primer cursor.\n"
                                 "Bandas laterales: un cursor central y N cursores a cada lado, "
                                 "equidistantes.")
        self.cb_cmode.currentIndexChanged.connect(
            lambda i: self.set_cursor_mode(self.cb_cmode.itemData(i)))
        c.addWidget(self.cb_cmode)
        self.lbl_count = QLabel("Armónicos:")
        self.sp_count = QSpinBox()
        self.sp_count.setRange(1, 20)
        self.sp_count.setValue(self._counts[CURSOR_HARMONICS])
        self.sp_count.valueChanged.connect(self._on_count_changed)
        c.addWidget(self.lbl_count)
        c.addWidget(self.sp_count)
        self.lbl_pos = QLabel("Fundamental:")
        self.sp_pos = QDoubleSpinBox()
        self.sp_pos.setDecimals(4)
        self.sp_pos.setRange(1e-9, 1e12)
        self.sp_pos.setStepType(QAbstractSpinBox.AdaptiveDecimalStepType)
        self.sp_pos.valueChanged.connect(self._on_pos_changed)
        c.addWidget(self.lbl_pos)
        c.addWidget(self.sp_pos)
        self.lbl_spacing = QLabel("Espaciado:")
        self.sp_spacing = QDoubleSpinBox()
        self.sp_spacing.setDecimals(4)
        self.sp_spacing.setRange(1e-9, 1e12)
        self.sp_spacing.setStepType(QAbstractSpinBox.AdaptiveDecimalStepType)
        self.sp_spacing.setValue(1.0)
        self.sp_spacing.valueChanged.connect(self._on_spacing_changed)
        c.addWidget(self.lbl_spacing)
        c.addWidget(self.sp_spacing)
        self.btn_place = QToolButton()
        self.btn_place.setText("Ubicar")
        self.btn_place.setToolTip("Coloca los cursores en una posición por defecto dentro de la vista")
        self.btn_place.clicked.connect(self.place_cursors)
        c.addWidget(self.btn_place)
        c.addStretch(1)
        self._spacing_widgets = [self.lbl_spacing, self.sp_spacing]
        for w in self._spacing_widgets:
            w.setVisible(False)
        self.cursor_bar.setVisible(False)

        self.lbl_readout = QLabel()
        self.lbl_readout.setTextFormat(Qt.RichText)
        self.lbl_readout.setWordWrap(True)
        self.lbl_readout.setVisible(False)

    # ------------------------------------------------------- API de datos --- #
    def add_curve(self, name, color, width=1.3):
        """Agrega una curva y devuelve su índice."""
        item = self.plot.plot(pen=pg.mkPen(color, width=width), name=name if self._legend else None,
                              autoDownsample=True, downsampleMethod="peak", clipToView=True)
        self._curves.append(dict(name=name, color=color, item=item, x=None, y=None, sorted=True))
        return len(self._curves) - 1

    def set_curve_data(self, index, x, y):
        x = np.asarray(x, dtype=float)
        y = np.asarray(y, dtype=float)
        c = self._curves[index]
        c["x"], c["y"] = x, y
        c["sorted"] = bool(len(x) < 2 or np.all(x[1:] >= x[:-1]))
        c["item"].setData(x, y)
        if self._cursor_enabled:
            self._update_cursors()

    def curve_data(self, index):
        c = self._curves[index]
        return c["x"], c["y"]

    def clear(self):
        """Borra los datos de todas las curvas (conserva curvas y cursores)."""
        for c in self._curves:
            c["x"] = c["y"] = None
            c["item"].setData([], [])
        if self._cursor_enabled:
            self._update_cursors()

    def set_labels(self, x_label=None, x_units=None, y_label=None, y_units=None):
        """Cambia títulos/unidades de los ejes (None = no modificar)."""
        if x_units is not None:
            self._xu = x_units
        if y_units is not None:
            self._yu = y_units
        if x_label:
            self.plot.setLabel("bottom", x_label, units=self._xu or None)
        if y_label:
            self.plot.setLabel("left", y_label, units=self._yu or None)
        suffix = f" {self._xu}" if self._xu else ""
        self.sp_spacing.setSuffix(suffix)
        self.sp_pos.setSuffix(suffix)

    # ----------------------------------------------------------- vista ----- #
    def set_drag_mode(self, mode):
        """'pan' | 'x' | 'y' | 'xy': acción del arrastre con el botón izquierdo."""
        self.vb.left_mode = mode
        self._mode_buttons[mode].setChecked(True)

    def reset_view(self, *_):
        """Vuelve al zoom por defecto (autoescalado en ambos ejes)."""
        self.vb.enableAutoRange(axis=pg.ViewBox.XYAxes)
        self.vb.autoRange()

    def set_x_range(self, lo, hi, padding=0.0):
        self.plot.setXRange(lo, hi, padding=padding)

    def link_x(self, other):
        """Sincroniza el eje horizontal con otro PlotViewer."""
        self.plot.setXLink(other.plot)

    # --------------------------------------------------------- cursores ----- #
    def cursors_enabled(self):
        return self._cursor_enabled

    def cursor_mode(self):
        return self._cursor_mode

    def cursor_position(self):
        """Posición de la primera línea (armónicos) o de la central (bandas laterales)."""
        return self._pos[self._cursor_mode]

    def cursor_spacing(self):
        """Espaciado de las bandas laterales."""
        return self._spacing

    def cursor_positions(self):
        """Lista con la posición x de todas las líneas del modo actual."""
        return [self._line_x(m) for m in self._mults()] if self._pos[self._cursor_mode] is not None else []

    def set_cursors_enabled(self, on):
        on = bool(on)
        self._cursor_enabled = on
        self.chk_cursor.blockSignals(True)
        self.chk_cursor.setChecked(on)
        self.chk_cursor.blockSignals(False)
        self.cursor_bar.setVisible(on)
        self.lbl_readout.setVisible(on)
        if on and (self._pos[self._cursor_mode] is None or self._spacing is None):
            self.place_cursors()
        else:
            self._update_cursors()

    def set_cursor_mode(self, mode):
        """CURSOR_HARMONICS ('harmonics') o CURSOR_SIDEBANDS ('sidebands')."""
        if mode not in (CURSOR_HARMONICS, CURSOR_SIDEBANDS):
            raise ValueError(mode)
        self._cursor_mode = mode
        self.cb_cmode.blockSignals(True)
        self.cb_cmode.setCurrentIndex(self.cb_cmode.findData(mode))
        self.cb_cmode.blockSignals(False)
        harm = mode == CURSOR_HARMONICS
        self.lbl_count.setText("Armónicos:" if harm else "Bandas por lado:")
        self.lbl_pos.setText("Fundamental:" if harm else "Central:")
        for w in self._spacing_widgets:
            w.setVisible(not harm)
        self.sp_count.blockSignals(True)
        self.sp_count.setRange(1, 20 if harm else 10)
        self.sp_count.setValue(self._counts[mode])
        self.sp_count.blockSignals(False)
        self.sp_pos.blockSignals(True)
        self.sp_pos.setRange(1e-9 if harm else -1e12, 1e12)
        self.sp_pos.blockSignals(False)
        if self._cursor_enabled:
            if self._pos[mode] is None or self._spacing is None:
                self.place_cursors()
            else:
                self._sync_spins()
                self._update_cursors()

    def set_cursor_count(self, n):
        """Nº de armónicos (modo armónicos) o de bandas por lado (modo bandas laterales)."""
        self.sp_count.setValue(int(n))

    def set_cursor_spacing(self, value):
        self.sp_spacing.setValue(float(value))

    def set_cursor_position(self, x, snap=True):
        """Coloca la primera línea / la central en x (con ajuste al dato más cercano)."""
        if snap:
            ci = self._active_curve()
            j = self._nearest_x(ci, x) if ci is not None else None
            if j is not None:
                x = float(self._curves[ci]["x"][j])
        if self._cursor_mode == CURSOR_HARMONICS:
            x = self._positive(x)
            if x is None:
                return
        self._pos[self._cursor_mode] = float(x)
        self._sync_spins()
        self._update_cursors()

    def place_cursors(self, *_):
        """Coloca los cursores en una posición por defecto dentro de la vista actual."""
        (xlo, xhi) = self.vb.viewRange()[0]
        (ylo, yhi) = self.vb.viewRange()[1]
        mode = self._cursor_mode
        n = self._counts[mode]
        if mode == CURSOR_HARMONICS:
            lo = max(xlo, 0.0)
            target = lo + 0.1 * (xhi - lo)
        else:
            target = 0.5 * (xlo + xhi)
            self._spacing = (xhi - xlo) / (2.0 * (n + 1)) or 1.0
        snap = self._snap(target, 0.5 * (ylo + yhi))
        if snap is not None:
            self._cursor_active, target = snap[0], snap[1]
        if mode == CURSOR_HARMONICS:
            target = self._positive(target) or max(xhi * 0.1, 1e-6)
        self._pos[mode] = float(target)
        if self._spacing is None:
            self._spacing = (xhi - xlo) / (2.0 * (self._counts[CURSOR_SIDEBANDS] + 1)) or 1.0
        self._sync_spins()
        self._update_cursors()

    def ensure_cursors_in_data(self):
        """Si los cursores quedaron fuera del rango de los datos, los reubica."""
        if not self._cursor_enabled:
            return
        xs = [c["x"] for c in self._curves if c["x"] is not None and len(c["x"])]
        pos = self._pos[self._cursor_mode]
        if not xs or pos is None:
            return
        lo, hi = min(np.min(x) for x in xs), max(np.max(x) for x in xs)
        if pos < lo or pos > hi:
            self.place_cursors()

    # -- estado interno de cursores
    def _mults(self):
        n = self._counts[self._cursor_mode]
        if self._cursor_mode == CURSOR_HARMONICS:
            return list(range(1, n + 1))
        return list(range(-n, n + 1))

    def _line_x(self, m):
        if self._cursor_mode == CURSOR_HARMONICS:
            return m * self._pos[CURSOR_HARMONICS]
        return self._pos[CURSOR_SIDEBANDS] + m * (self._spacing or 1.0)

    def _tag(self, m):
        if self._cursor_mode == CURSOR_HARMONICS:
            return f"H{m}"
        return "C" if m == 0 else f"{m:+d}"

    def _is_base(self, m):
        return m == (1 if self._cursor_mode == CURSOR_HARMONICS else 0)

    def _sync_spins(self):
        for spin, val in ((self.sp_pos, self._pos[self._cursor_mode]), (self.sp_spacing, self._spacing)):
            if val is not None:
                spin.blockSignals(True)
                spin.setValue(val)
                spin.blockSignals(False)

    def _on_count_changed(self, n):
        self._counts[self._cursor_mode] = int(n)
        self._update_cursors()

    def _on_pos_changed(self, v):
        self._pos[self._cursor_mode] = float(v)
        self._update_cursors()

    def _on_spacing_changed(self, v):
        self._spacing = float(v)
        self._update_cursors()

    def _positive(self, x):
        """Para armónicos la fundamental debe ser > 0: si no, usa el primer dato positivo."""
        if x > 0:
            return float(x)
        ci = self._active_curve()
        if ci is None:
            return None
        xs = self._curves[ci]["x"]
        pos = xs[xs > 0]
        return float(pos.min()) if len(pos) else None

    def _active_curve(self):
        def has_data(i):
            c = self._curves[i]
            return c["x"] is not None and len(c["x"]) > 0
        if 0 <= self._cursor_active < len(self._curves) and has_data(self._cursor_active):
            return self._cursor_active
        for i in range(len(self._curves)):
            if has_data(i):
                return i
        return None

    def _snap(self, mx, my):
        """Dato más cercano a (mx, my) entre todas las curvas, en distancia de píxeles
        (considera el eje horizontal y el vertical). Devuelve (curva, x, y) o None."""
        (xr, yr) = self.vb.viewRange()
        w, h = max(self.vb.width(), 1.0), max(self.vb.height(), 1.0)
        xspan = (xr[1] - xr[0]) or 1.0
        yspan = (yr[1] - yr[0]) or 1.0
        best = None
        for ci, c in enumerate(self._curves):
            x, y = c["x"], c["y"]
            if x is None or len(x) == 0:
                continue
            lo, hi = 0, len(x)
            if c["sorted"]:
                lo = max(int(np.searchsorted(x, xr[0])) - 1, 0)
                hi = min(int(np.searchsorted(x, xr[1])) + 1, len(x))
                if hi <= lo:
                    lo, hi = 0, len(x)
            xs, ys = x[lo:hi], y[lo:hi]
            d2 = ((xs - mx) / xspan * w) ** 2 + ((ys - my) / yspan * h) ** 2
            d2 = np.where(np.isfinite(d2), d2, np.inf)
            i = int(np.argmin(d2))
            if np.isfinite(d2[i]) and (best is None or d2[i] < best[0]):
                best = (d2[i], ci, lo + i)
        if best is None:
            return None
        _, ci, i = best
        return ci, float(self._curves[ci]["x"][i]), float(self._curves[ci]["y"][i])

    def _nearest_x(self, ci, xq):
        """Índice del dato de la curva ci más cercano a xq (solo eje x); None si está fuera."""
        if ci is None:
            return None
        x = self._curves[ci]["x"]
        if x is None or len(x) == 0:
            return None
        if self._curves[ci]["sorted"]:
            j = int(np.searchsorted(x, xq))
            cand = [k for k in (j - 1, j) if 0 <= k < len(x)]
            j = min(cand, key=lambda k: abs(x[k] - xq))
            step = (x[-1] - x[0]) / max(len(x) - 1, 1)
            if xq < x[0] - step or xq > x[-1] + step:
                return None
            return j
        return int(np.argmin(np.abs(x - xq)))

    def _make_lines(self):
        for ln in self._cursor_lines:
            self.plot.removeItem(ln)
        self._cursor_lines = []
        self._line_mults = self._mults()
        for i, m in enumerate(self._line_mults):
            base = self._is_base(m)
            pen = pg.mkPen("#d84315", width=2.2) if base else \
                pg.mkPen("#ef6c00", width=1.3, style=Qt.DashLine)
            ln = pg.InfiniteLine(
                angle=90, movable=True, pen=pen, hoverPen=pg.mkPen("#ff0000", width=3),
                label=f"{self._tag(m)}: {{value:.6g}}",
                labelOpts={"position": 0.97 if base else 0.90, "color": "#bf360c",
                           "fill": (255, 255, 255, 200), "movable": False})
            ln.setZValue(10)
            ln.sigDragged.connect(lambda _l, i=i: self._on_line_dragged(i))
            self.plot.addItem(ln, ignoreBounds=True)
            self._cursor_lines.append(ln)

    def _update_cursors(self):
        mode = self._cursor_mode
        if not self._cursor_enabled or self._pos[mode] is None:
            for ln in self._cursor_lines:
                self.plot.removeItem(ln)
            self._cursor_lines, self._lines_key = [], None
            self._markers.setData(x=[], y=[])
            self.lbl_readout.setText("")
            return
        key = (mode, self._counts[mode])
        if key != self._lines_key:
            self._make_lines()
            self._lines_key = key
        ci = self._active_curve()
        px, py, parts = [], [], []
        self._updating = True
        try:
            for ln, m in zip(self._cursor_lines, self._line_mults):
                xk = self._line_x(m)
                ln.setValue(xk)
                j = self._nearest_x(ci, xk)
                tag = f"<b>{self._tag(m)}</b>"
                if j is None:
                    parts.append(f"{tag}: —")
                else:
                    c = self._curves[ci]
                    xd, yd = float(c["x"][j]), float(c["y"][j])
                    px.append(xd)
                    py.append(yd)
                    parts.append(f"{tag} {xd:.6g}{' ' + self._xu if self._xu else ''} → "
                                 f"{yd:.6g}{' ' + self._yu if self._yu else ''}")
        finally:
            self._updating = False
        if ci is not None:
            self._markers.setBrush(pg.mkBrush(self._curves[ci]["color"]))
        self._markers.setData(x=px, y=py)
        xu = f" {self._xu}" if self._xu else ""
        head = ""
        if len(self._curves) > 1 and ci is not None:
            head = f"Curva <b>{self._curves[ci]['name']}</b> &nbsp;│&nbsp; "
        if mode == CURSOR_HARMONICS:
            head += f"f1 = {self._pos[mode]:.6g}{xu} &nbsp;│&nbsp; "
        else:
            head += f"Δ = {self._spacing:.6g}{xu} &nbsp;│&nbsp; "
        self.lbl_readout.setText(head + " &nbsp;│&nbsp; ".join(parts))
        self.cursorsChanged.emit()

    # eventos del mouse
    def _on_mouse_moved(self, scene_pos):
        self._mouse_view = self.vb.mapSceneToView(scene_pos)

    def _on_clicked(self, ev):
        if (not self._cursor_enabled or ev.button() != Qt.LeftButton or ev.double()
                or not self.vb.sceneBoundingRect().contains(ev.scenePos())):
            return
        p = self.vb.mapSceneToView(ev.scenePos())
        snap = self._snap(p.x(), p.y())
        x = p.x()
        if snap is not None:
            self._cursor_active, x = snap[0], snap[1]
        self._set_base(x)

    def _set_base(self, x):
        if self._cursor_mode == CURSOR_HARMONICS:
            x = self._positive(x)
            if x is None:
                return
        self._pos[self._cursor_mode] = float(x)
        self._sync_spins()
        self._update_cursors()

    def _on_line_dragged(self, i):
        if self._updating or i >= len(self._line_mults):
            return
        ln, m = self._cursor_lines[i], self._line_mults[i]
        p = self._mouse_view
        # x: posición actual de la línea; y: última posición vertical del mouse
        my = p.y() if p is not None else float(np.mean(self.vb.viewRange()[1]))
        snap = self._snap(ln.value(), my)
        if snap is None:
            sx = ln.value()
        else:
            self._cursor_active, sx = snap[0], snap[1]
        mode = self._cursor_mode
        if mode == CURSOR_HARMONICS:
            base = sx / m                       # la línea m-ésima fija la fundamental
            if base > 0:
                self._pos[mode] = base
        elif m == 0:
            self._pos[mode] = sx
        else:
            d = (sx - self._pos[mode]) / m      # la línea m-ésima fija el espaciado
            if d > 0:
                self._spacing = d
        self._sync_spins()
        self._update_cursors()


# --------------------------------------------------------------------------- #
# Interfaz gráfica
# --------------------------------------------------------------------------- #
class MainWindow(QMainWindow):
    def __init__(self):
        super().__init__()
        self.setWindowTitle("WTVB05 – Adquisición y análisis de vibración")
        self.resize(1350, 820)
        self.sensor = None
        self.thread = None
        self.worker = None
        self.buf = GrowBuffer()
        self.live = False
        self.meas = {}
        self.spec = None
        self.fail_msg = None
        self._saved_duration = 10.0
        self._build_ui()
        self.refresh_ports()
        self.on_mode_changed()

    # -- construcción de la UI --------------------------------------------- #
    def _build_ui(self):
        central = QWidget()
        self.setCentralWidget(central)
        root = QHBoxLayout(central)

        left = QWidget()
        left.setFixedWidth(390)
        lv = QVBoxLayout(left)
        root.addWidget(left)

        # Conexión
        g = QGroupBox("Conexión")
        f = QFormLayout(g)
        self.cb_port = QComboBox()
        self.btn_refresh = QPushButton("↻")
        self.btn_refresh.setFixedWidth(32)
        self.btn_refresh.setToolTip("Actualizar lista de puertos")
        self.btn_refresh.clicked.connect(self.refresh_ports)
        row = QHBoxLayout()
        row.addWidget(self.cb_port, 1)
        row.addWidget(self.btn_refresh)
        f.addRow("Puerto:", row)
        self.cb_baud = QComboBox()
        for b in BAUDS:
            self.cb_baud.addItem(str(b), b)
        self.cb_baud.setCurrentText("9600")
        f.addRow("Baudios:", self.cb_baud)
        self.sp_addr = QSpinBox()
        self.sp_addr.setRange(1, 0x7F)
        self.sp_addr.setDisplayIntegerBase(16)
        self.sp_addr.setPrefix("0x")
        self.sp_addr.setValue(0x50)
        f.addRow("Dirección Modbus:", self.sp_addr)
        self.btn_connect = QPushButton("Conectar")
        self.btn_connect.clicked.connect(self.toggle_connection)
        f.addRow(self.btn_connect)
        self.lbl_conn = QLabel("Desconectado")
        f.addRow(self.lbl_conn)
        self.grp_conn = g
        lv.addWidget(g)

        # Medición
        g = QGroupBox("Medición")
        f = QFormLayout(g)
        self.cb_mode = QComboBox()
        self.cb_mode.addItem("Consulta continua (Modbus)", "poll")
        self.cb_mode.addItem("Ráfaga FIFO 1024 muestras (alta frecuencia)", "fifo")
        self.cb_mode.currentIndexChanged.connect(self.on_mode_changed)
        f.addRow("Modo:", self.cb_mode)
        self.cb_fs = QComboBox()
        self.cb_fs.currentIndexChanged.connect(self.on_fs_changed)
        f.addRow("Frec. de muestreo:", self.cb_fs)
        self.sp_dur = QDoubleSpinBox()
        self.sp_dur.setRange(0.1, 3600)
        self.sp_dur.setDecimals(3)
        self.sp_dur.setSuffix(" s")
        self.sp_dur.setValue(10)
        f.addRow("Tiempo de medición:", self.sp_dur)
        self.chk_rt = QCheckBox("Mostrar forma de onda en tiempo real")
        self.chk_rt.setChecked(True)
        f.addRow(self.chk_rt)
        self.lbl_mode_info = QLabel()
        self.lbl_mode_info.setWordWrap(True)
        self.lbl_mode_info.setStyleSheet("color: #555; font-size: 11px;")
        self.lbl_mode_info.setMinimumHeight(75)
        self.lbl_mode_info.setAlignment(Qt.AlignTop | Qt.AlignLeft)
        f.addRow(self.lbl_mode_info)
        row = QHBoxLayout()
        self.btn_start = QPushButton("▶ Iniciar")
        self.btn_stop = QPushButton("■ Detener")
        self.btn_start.clicked.connect(self.start_measurement)
        self.btn_stop.clicked.connect(self.stop_measurement)
        row.addWidget(self.btn_start)
        row.addWidget(self.btn_stop)
        f.addRow(row)
        self.progress = QProgressBar()
        self.progress.setRange(0, 1000)
        self.progress.setValue(0)
        f.addRow(self.progress)
        self.grp_meas = g
        lv.addWidget(g)

        # Análisis
        g = QGroupBox("Visualización y análisis")
        f = QFormLayout(g)
        self.cb_win = QComboBox()
        self.cb_win.addItems(["Hann", "Hamming", "Blackman", "Rectangular"])
        self.chk_dc_wave = QCheckBox("Quitar DC de la forma de onda (centrar en 0)")
        self.chk_dc_wave.setToolTip("Resta a cada eje su valor medio (incluye la gravedad). "
                                    "También se aplica al CSV de la forma de onda.")
        self.chk_dc_wave.toggled.connect(self.refresh_waveform)
        self.chk_dc = QCheckBox("Quitar componente DC en el FFT")
        self.chk_dc.setChecked(True)
        self.cb_scale = QComboBox()
        self.cb_scale.addItems(["Amplitud (g)", "dB (ref. 1 g)"])
        self.cb_win.currentIndexChanged.connect(self.update_spectrum)
        self.cb_scale.currentIndexChanged.connect(lambda *_: self.update_spectrum(reset=True))
        self.chk_dc.toggled.connect(self.update_spectrum)
        f.addRow(self.chk_dc_wave)
        f.addRow("Ventana:", self.cb_win)
        f.addRow("Escala:", self.cb_scale)
        f.addRow(self.chk_dc)
        lv.addWidget(g)

        # Exportar
        g = QGroupBox("Exportar")
        v = QVBoxLayout(g)
        self.btn_exp_wave = QPushButton("Forma de onda → CSV")
        self.btn_exp_spec = QPushButton("Espectro → CSV")
        self.btn_exp_wave.clicked.connect(self.export_waveform)
        self.btn_exp_spec.clicked.connect(self.export_spectrum)
        v.addWidget(self.btn_exp_wave)
        v.addWidget(self.btn_exp_spec)
        lv.addWidget(g)
        lv.addStretch(1)

        # Gráficos
        tabs = QTabWidget()
        root.addWidget(tabs, 1)

        wave = QSplitter(Qt.Vertical)
        wave.setChildrenCollapsible(False)
        self.wave_views = []
        for i, name in enumerate("XYZ"):
            v = PlotViewer(x_label="Tiempo" if i == 2 else "", x_units="s",
                           y_label=f"Aceleración {name}", y_units="g", compact=True)
            v.add_curve(name, AXIS_COLORS[i])
            if i > 0:
                v.link_x(self.wave_views[0])
            self.wave_views.append(v)
            wave.addWidget(v)
            wave.setStretchFactor(i, 1)
        wave.setSizes([1000, 1000, 1000])
        tabs.addTab(wave, "Forma de onda")

        spec = QWidget()
        sl = QVBoxLayout(spec)
        self.spec_view = PlotViewer(x_label="Frecuencia", x_units="Hz",
                                    y_label="Amplitud", y_units="g", legend=True)
        for i, n in enumerate("XYZ"):
            self.spec_view.add_curve(n, AXIS_COLORS[i])
        sl.addWidget(self.spec_view, 1)
        self.lbl_spec = QLabel("Sin datos. Realiza una medición.")
        self.lbl_spec.setTextFormat(Qt.RichText)
        sl.addWidget(self.lbl_spec)
        tabs.addTab(spec, "Espectro (FFT)")

        self.set_busy(False)
        self.statusBar().showMessage("Listo. Conecta el sensor para empezar.")

    # -- puertos / conexión ------------------------------------------------- #
    def refresh_ports(self):
        current = self.cb_port.currentData()
        self.cb_port.clear()
        for p in sorted(list_ports.comports(), key=lambda p: p.device):
            self.cb_port.addItem(f"{p.device} – {p.description}", p.device)
        self.cb_port.addItem("Simulador (sin sensor)", SIM_PORT)
        idx = self.cb_port.findData(current)
        if idx >= 0:
            self.cb_port.setCurrentIndex(idx)

    def toggle_connection(self):
        if self.sensor is not None:
            self.sensor.close()
            self.sensor = None
            self.lbl_conn.setText("Desconectado")
            self.btn_connect.setText("Conectar")
            self.set_busy(False)
            return
        port = self.cb_port.currentData()
        QApplication.setOverrideCursor(Qt.WaitCursor)
        try:
            if port == SIM_PORT:
                sensor = SimulatedSensor()
            else:
                sensor = ModbusSensor(port, self.cb_baud.currentData(), self.sp_addr.value())
            try:
                sensor.read_acc()
                temp = sensor.read_temperature()
            except SensorError:
                sensor.close()
                raise
        except SensorError as e:
            QApplication.restoreOverrideCursor()
            QMessageBox.critical(self, "No se pudo conectar", str(e))
            return
        QApplication.restoreOverrideCursor()
        self.sensor = sensor
        self.lbl_conn.setText(f"Conectado – Temperatura: {temp:.1f} °C")
        self.btn_connect.setText("Desconectar")
        self.set_busy(False)
        self.statusBar().showMessage("Sensor conectado.")

    # -- configuración de medición ----------------------------------------- #
    def on_mode_changed(self):
        mode = self.cb_mode.currentData()
        self.cb_fs.blockSignals(True)
        self.cb_fs.clear()
        if mode == "poll":
            for r in POLL_RATES:
                self.cb_fs.addItem(f"{r} Hz", r)
            self.cb_fs.setCurrentIndex(POLL_RATES.index(20))
            self.sp_dur.setValue(self._saved_duration)
            self.lbl_mode_info.setText(
                "Lee AX/AY/AZ por Modbus. La frecuencia real está limitada por los "
                "baudios (≈ baudios/190 Hz): con 9600 baud ≈ 50 Hz; con 115200 baud "
                "se alcanzan los 200 Hz.")
        else:
            if self.sp_dur.isEnabled():
                self._saved_duration = self.sp_dur.value()
            for code, fs, text in SR_OPTIONS:
                self.cb_fs.addItem(text, (code, fs))
            self.cb_fs.setCurrentIndex(3)
            self.lbl_mode_info.setText(
                "Captura única de 1024 muestras a la frecuencia interna del sensor. "
                "Cambia el registro SR (0x29) y lo guarda en la memoria del sensor. "
                "El tiempo de medición es 1024/fs.")
        self.cb_fs.blockSignals(False)
        self.on_fs_changed()
        self.set_busy(self.worker is not None and self.thread is not None
                      and self.thread.isRunning())

    def on_fs_changed(self):
        if self.cb_mode.currentData() == "fifo" and self.cb_fs.currentData():
            self.sp_dur.setValue(FIFO_SAMPLES / self.cb_fs.currentData()[1])

    def set_busy(self, busy: bool):
        connected = self.sensor is not None
        fifo = self.cb_mode.currentData() == "fifo"
        self.btn_start.setEnabled(connected and not busy)
        self.btn_stop.setEnabled(busy)
        self.grp_conn.setEnabled(not busy)
        self.cb_mode.setEnabled(not busy)
        self.cb_fs.setEnabled(not busy)
        self.sp_dur.setEnabled(not busy and not fifo)
        self.chk_rt.setEnabled(not busy and not fifo)
        has_data = self.buf.n >= 2
        self.btn_exp_wave.setEnabled(not busy and has_data)
        self.btn_exp_spec.setEnabled(not busy and self.spec is not None)

    # -- medición ----------------------------------------------------------- #
    def start_measurement(self):
        if self.sensor is None:
            return
        mode = self.cb_mode.currentData()
        if mode == "poll":
            fs, sr_code, duration = self.cb_fs.currentData(), None, self.sp_dur.value()
            baud = getattr(self.sensor, "baud", None)
            if baud and fs > 0.9 * baud / 190:
                self.statusBar().showMessage(
                    f"Aviso: con {baud} baud el máximo teórico es ≈{baud / 190:.0f} Hz; "
                    "la frecuencia real será menor.")
        else:
            sr_code, fs = self.cb_fs.currentData()
            duration = FIFO_SAMPLES / fs
        realtime = self.chk_rt.isChecked() and mode == "poll"

        self.buf.clear()
        self.spec = None
        for v in self.wave_views + [self.spec_view]:
            v.clear()
        self.lbl_spec.setText("Midiendo…")
        self.meas = dict(mode=mode, fs=fs, duration=duration)
        self.live = realtime
        self.fail_msg = None
        self.progress.setValue(0)
        if mode == "fifo":
            self.progress.setRange(0, 0)       # indicador de actividad
        else:
            self.progress.setRange(0, 1000)
        self.set_busy(True)

        self.thread = QThread()
        self.worker = AcquisitionWorker(self.sensor, mode, fs, duration, realtime, sr_code)
        self.worker.moveToThread(self.thread)
        self.thread.started.connect(self.worker.run)
        self.worker.chunk.connect(self.on_chunk)
        self.worker.progress.connect(self.on_progress)
        self.worker.failed.connect(self.on_failed)
        self.worker.done.connect(self.on_done)
        self.thread.finished.connect(self.worker.deleteLater)
        self.thread.start()
        if not self.statusBar().currentMessage().startswith("Aviso"):
            self.statusBar().showMessage("Midiendo…")

    def stop_measurement(self):
        if self.worker is not None:
            self.worker.stop()

    @Slot(object)
    def on_chunk(self, chunk):
        self.buf.append(chunk)
        if self.live:
            self.update_live()

    @Slot(float)
    def on_progress(self, elapsed):
        d = self.meas.get("duration", 0)
        if d > 0 and self.meas.get("mode") == "poll":
            self.progress.setValue(int(min(1.0, elapsed / d) * 1000))

    @Slot(str)
    def on_failed(self, msg):
        self.fail_msg = msg

    @Slot(str)
    def on_done(self, msg):
        self.thread.quit()
        self.thread.wait()
        self.live = False
        self.progress.setRange(0, 1000)
        self.progress.setValue(1000 if not msg.startswith("Medición detenida") else self.progress.value())
        if self.fail_msg:
            QMessageBox.critical(self, "Error de adquisición", self.fail_msg)
        n = self.buf.n
        if n >= 2:
            self.show_final()
            d = self.buf.view
            span = d[-1, 0] - d[0, 0]
            fs_eff = (n - 1) / span if span > 0 else float("nan")
            text = (f"{n} muestras en {span:.2f} s – frecuencia efectiva {fs_eff:.1f} Hz "
                    f"(solicitada {self.meas['fs']} Hz)")
            if msg:
                text += f". {msg}"
            if self.meas["mode"] == "poll" and fs_eff < 0.95 * self.meas["fs"]:
                text += ". La frecuencia efectiva es menor que la pedida: sube los baudios del sensor."
            self.statusBar().showMessage(text)
        else:
            self.lbl_spec.setText("Sin datos.")
            self.statusBar().showMessage(msg or "No se obtuvieron datos.")
        self.set_busy(False)
        try:
            self.lbl_conn.setText(f"Conectado – Temperatura: {self.sensor.read_temperature():.1f} °C")
        except (SensorError, AttributeError):
            pass

    # -- gráficos ----------------------------------------------------------- #
    def update_live(self):
        d = self.buf.view
        if len(d) == 0:
            return
        t = d[:, 0]
        t_last = t[-1]
        i0 = int(np.searchsorted(t, t_last - LIVE_WINDOW_S))
        for k in range(3):
            y = d[i0:, k + 1]
            if self.chk_dc_wave.isChecked():
                y = y - y.mean()          # media de la ventana visible
            self.wave_views[k].set_curve_data(0, t[i0:], y)
        lo = max(0.0, t_last - LIVE_WINDOW_S)
        hi = max(t_last, min(LIVE_WINDOW_S, self.meas.get("duration", LIVE_WINDOW_S)))
        self.wave_views[0].set_x_range(lo, hi, padding=0.01)

    def waveform_data(self):
        """Datos (t, ax, ay, az) tal como se muestran: con o sin DC según la casilla."""
        d = self.buf.view
        if self.chk_dc_wave.isChecked() and len(d) > 0:
            d = d.copy()
            d[:, 1:] -= d[:, 1:].mean(axis=0)
        return d

    def refresh_waveform(self, *_):
        if self.buf.n < 2 or self.live:
            return
        d = self.waveform_data()
        for k in range(3):
            self.wave_views[k].set_curve_data(0, d[:, 0], d[:, k + 1])
            self.wave_views[k].reset_view()
            self.wave_views[k].ensure_cursors_in_data()

    def show_final(self):
        self.refresh_waveform()
        self.update_spectrum(reset=True)

    def update_spectrum(self, *_, reset=False):
        d = self.buf.view
        if len(d) < 16 or (self.thread is not None and self.thread.isRunning()):
            return
        t = d[:, 0]
        span = t[-1] - t[0]
        if span <= 0:
            return
        n = len(t)
        fs_eff = (n - 1) / span
        tu = t[0] + np.arange(n) / fs_eff        # malla uniforme (corrige jitter de timestamps)
        amps = []
        for k in range(3):
            x = np.interp(tu, t, d[:, k + 1])
            f, a = compute_spectrum(x, fs_eff, self.cb_win.currentText(), self.chk_dc.isChecked())
            amps.append(a)
        amps = np.column_stack(amps)
        self.spec = (f, amps)
        db = self.cb_scale.currentIndex() == 1
        self.spec_view.set_labels(y_label="Amplitud", y_units="dB re 1 g" if db else "g")
        for k in range(3):
            y = 20 * np.log10(np.maximum(amps[:, k], 1e-9)) if db else amps[:, k]
            self.spec_view.set_curve_data(k, f, y)
        if reset:
            self.spec_view.reset_view()
            self.spec_view.ensure_cursors_in_data()
        peaks = []
        for k, name in enumerate("XYZ"):
            i = 1 + int(np.argmax(amps[1:, k]))
            peaks.append(f"<span style='color:{AXIS_COLORS[k]}'><b>{name}</b></span>: "
                         f"{f[i]:.2f} Hz ({amps[i, k]:.4f} g)")
        self.lbl_spec.setText(
            "Pico dominante → " + " &nbsp;|&nbsp; ".join(peaks) +
            f"<br>fs = {fs_eff:.1f} Hz, N = {n}, Δf = {fs_eff / n:.3f} Hz")
        self.set_busy(False)

    # -- exportación --------------------------------------------------------- #
    def _save_csv(self, title, prefix, data, header):
        default = f"{prefix}_{time.strftime('%Y%m%d_%H%M%S')}.csv"
        path, _ = QFileDialog.getSaveFileName(self, title, default, "CSV (*.csv)")
        if not path:
            return
        if not path.lower().endswith(".csv"):
            path += ".csv"
        try:
            np.savetxt(path, data, delimiter=",", header=header, comments="", fmt="%.6f")
        except OSError as e:
            QMessageBox.critical(self, "Error al guardar", str(e))
            return
        self.statusBar().showMessage(f"Guardado: {path}")

    def export_waveform(self):
        if self.buf.n >= 2:
            self._save_csv("Exportar forma de onda", "wtvb05_onda", self.waveform_data(),
                           "tiempo_s,ax_g,ay_g,az_g")

    def export_spectrum(self):
        if self.spec is not None:
            f, amps = self.spec
            self._save_csv("Exportar espectro", "wtvb05_espectro",
                           np.column_stack([f, amps]), "frecuencia_hz,ax_g,ay_g,az_g")

    # -- cierre -------------------------------------------------------------- #
    def closeEvent(self, event):
        if self.thread is not None and self.thread.isRunning():
            self.worker.stop()
            self.thread.quit()
            self.thread.wait(5000)
        if self.sensor is not None:
            self.sensor.close()
        super().closeEvent(event)


def main():
    app = QApplication(sys.argv)
    w = MainWindow()
    w.show()
    sys.exit(app.exec())


if __name__ == "__main__":
    main()