# Ctwo Camera

Aplicación de cámara para el Motorola Edge 50 Ultra (ctwo) sobre LineageOS 24. [In English](README.md)

Usa Camera2 directamente, sin bibliotecas de cámara intermedias.

## Modos
| Modo | Qué hace | Cámara que abre |
|---|---|---|
| Foto | JPEG de la cámara, o **mejorada**: 8 tomas RAW unidas por nuestro motor, en el momento o cuando vos digas. [Cómo funciona](docs/mejora.es.md) | lógica (zoom continuo); física al mejorar |
| Noche | 12 RAW a mano o 16 apoyado, con tiempos largos; guarda también el DNG fusionado | física |
| Retrato | desenfoque en vivo de la cámara | física |
| Pro | ISO, tiempo, foco, temperatura de color, EV, RAW + JPEG, horquillado de 3 o 5 | física |
| Video | hasta 4K60, HLG10, estabilización, pausa, foto durante el video a 30 fps. Cambia de lente mientras graba | lógica en Auto y a 30 fps; física a 24 y 60 |
| Video Pro | lo anterior con controles manuales y perfil plano, hasta 1080p a 240. El zoom queda en las cámaras que tienen los fps elegidos | física |
| Cámara lenta | 1080p y 720p, a 120 y 240 (120 en la frontal) | principal física |
| Cámara rápida | 5x a 300x | lógica |
| Panorámica | une cuadros de la vista previa mientras se barre | principal física |
| Estelas | suma o promedia cuadros durante 2 a 60 s | física |
| Documento | encuentra la hoja, la endereza y limpia sombras | física |

Además: lectura de QR y códigos, estilos, cuadrícula, nivel, histograma, resaltado de foco, rayas de sobreexposición, falso color, temporizador, ráfaga manteniendo el disparador, teclas de volumen, ubicación opcional, foto o video a pedido de otra aplicación.

## Gestos
- Tocar enfoca y mide ahí. Deslizar hacia arriba o abajo después cambia la luz.
- Mantener apretado fija foco y luz hasta el próximo toque.
- Deslizar sobre los botones de lente abre la regla de zoom.
- El botón con borde de arriba abre la proporción (4:3, 16:9, 20:9, 1:1), la resolución y los cuadros por segundo.
- En Video, con los fps en Auto se cambia de lente sin cortes. A 24 o 60 fijos la app abre la otra cámara: la imagen se detiene cerca de medio segundo y el sonido sigue.

## Código
- `Lens.kt`: qué puede cada cámara, leído del teléfono. `Engine.kt`: sesión, pedidos, fotos y ráfagas. `Recorder.kt`: video. `Preview.kt`: vista previa por GPU. `Storage.kt`: guardado. `SettingsScreen.kt`: ajustes. `Telemetry.kt`: registro por cuadro. `MainActivity.kt`: pantalla.
- `jni/raw.cpp`: fusión y revelado RAW. `jni/image.cpp`: panorámica, documento, estilos, estelas.
- `prueba/`: pruebas en la PC. `tools/informe.py`: resume el registro de un video.

## Pruebas en la PC
```
cd prueba
g++ -std=c++20 -O3 -march=native -o prueba prueba.cpp ../jni/raw.cpp ../jni/image.cpp -lpthread && ./prueba
python3 ../tools/test_informe.py
```
`sombreador.cpp` compara el filtro de la vista previa con el que se guarda.

## Límites conocidos
- La resolución de 50 y 64 MP no la expone el proveedor de cámara.
- Panorámica y Estelas usan cuadros de la vista previa, no RAW: tienen menos resolución que una foto.
- En Multicuadro y Noche el zoom entre lentes es un recorte.
- No se abre desde la pantalla bloqueada: si dos aplicaciones atienden ese atajo, el sistema muestra un selector. Mientras convivan, lo atiende Aperture.
