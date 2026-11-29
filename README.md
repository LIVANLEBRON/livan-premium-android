# LIVAN PREMIUM (AuraWave Music) — Android APK

Reproductor musical nativo para Android con motor Hi-Fi, descarga directa de YouTube en M4A, clasificación automática por géneros, carga progresiva de portadas para toda la biblioteca y **servidor web Wi-Fi integrado** para compartir toda la app con otros celulares sin instalar nada.

## Descarga directa del APK
Descarga la última versión compilada desde la sección **[Releases](../../releases/latest)** (`AuraWaveMusic.apk`).

## Características principales
- **Biblioteca completa offline**: escanea automáticamente tus carpetas de música (`Music`, `Download/Música`, `Music/AuraWave`, MediaStore) excluyendo notas de voz de WhatsApp.
- **Portadas automáticas para todas las canciones**: extracción embebida + MediaStore + respaldo online (iTunes y miniaturas de YouTube) con carga progresiva en segundo plano sin pausar la interfaz.
- **Aleatorio real sin repeticiones**: algoritmo Fisher-Yates sobre toda la biblioteca y listas, con historial de retroceso real.
- **YouTube M4A nativo integrado**: busca canciones o pega enlaces de YouTube, escucha en vivo y descarga en M4A con portada y género detectado automáticamente.
- **Clasificación por géneros**: incluye espacio destacado para **Música Cristiana**, Bachata, Salsa, Merengue, Dembow, Reggaetón, Cumbia, Vallenato, Baladas y más.
- **Servidor Wi-Fi Web completo (`:8090`)**:
  - Interfaz web **LIVAN PREMIUM Web** adaptada para celulares y PC sin instalar aplicaciones.
  - Ver portadas reales, reproducir con soporte HTTP Range 206 + pantalla apagada (Media Session) y descargar cualquier canción de tu biblioteca al celular visitante.
  - Buscar en YouTube, escuchar en vivo y descargar M4A directo desde el navegador del otro celular (o guardar en el celular anfitrión).
  - Subir archivos de audio desde otros dispositivos por Wi-Fi.
- **Ecualizador Hi-Fi, Bass Boost, temporizador de sueño y MediaSession** compatible con pantalla de bloqueo, audífonos Bluetooth/cable y Samsung Galaxy Fit3.

## Compilación en Termux / Linux
Requisitos: `aapt2`, `d8`, `apksigner`, `openjdk-17` (o `javac 11+`), `python3`, y `sdk/android-34.jar`.

```bash
bash build_apk.sh
```

El APK firmado se genera en `dist/AuraWaveMusic.apk` y se copia automáticamente a `/storage/emulated/0/Download/AuraWaveMusic.apk`.
