import numpy as np
from scipy.signal import get_window, stft, coherence
import matplotlib.pyplot as plt

def generar_senal(componentes, fs, duracion=1.0):
    # Vector de tiempo dependiente de la frecuencia de muestreo (fs)
    x = np.arange(0, duracion, 1/fs)
    y = np.zeros(len(x))
    
    for i in range(componentes.shape[0]):
        amplitud = componentes[i, 0]
        frecuencia = componentes[i, 1]
        
        # Conversión interna de grados a radianes
        fase_rad = np.deg2rad(componentes[i, 2]) 
        
        # Suma de la componente actual a la señal resultante
        y += amplitud * np.cos(2 * np.pi * frecuencia * x + fase_rad)
        
    return x, y

def apply_window(y,window='hann'):
    window = get_window(window,y.size)
    y_out = y*window
    return y_out

def FFT(x, y, f_corte=0.2):
    N = x.size
    # dt es el espaciamiento entre muestras consecutivas
    dt = (x[-1] - x[0]) / (N - 1)
    
    # Frecuencias correspondientes a la transformada real (rfft)
    frec = np.fft.rfftfreq(N, d=dt)
    
    # Cálculo de la FFT normalizada ortogonalmente
    out = np.fft.rfft(y, n=None, axis=-1, norm="forward")
    amp = 2*np.absolute(out)
    fase = np.angle(out, deg=True)
    
    # Reemplazar por 0 las amplitudes para frecuencias menores que f_corte
    amp[frec < f_corte] = 0.0
    
    return frec, amp, fase

def STFT(x,y,nperseg=1024,overlap=10):
    N = x.size
    dt = (x[-1] - x[0]) / (N - 1)
    f, t, Zxx = stft(y,1/dt,nperseg=nperseg,noverlap=overlap)
    return f, t, np.abs(Zxx)

def coherencia(y1,y2,fs,nperseg=256, overlap=128):
    if y1.size != y2.size:
        raise ValueError("Las señales deben tener del mismo tamaño")
    
    frec, C_y1y2 = coherence(y1,y2,fs=fs,nperseg=nperseg, noverlap=overlap)
    return frec, C_y1y2