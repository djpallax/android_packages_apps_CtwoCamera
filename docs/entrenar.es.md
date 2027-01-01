# Entrenar la red con tus propias fotos

[In English](training.md)

La red quita el ruido de las fotos mejoradas y corre en la NPU del teléfono. Se entrena en una PC con las tomas RAW de la misma cámara, así aprende el ruido de estos sensores.

## Qué hace falta
- Una PC con Linux y una placa NVIDIA. Con una RTX 3090 tarda unos 40 minutos.
- `g++`, `adb` y Python 3 con `numpy`, `tinygrad` (probado con 0.15.0) y `nvidia-cuda-nvrtc-cu12`.
- Unos 200 MB por foto, en el teléfono y en la PC.

## 1. Juntar fotos
1. En la cámara: Ajustes → activar **Registro de diagnóstico** y la mejora de fotos.
2. Sacar las fotos y mejorarlas desde "Fotos para mejorar". Las tomas se copian recién al mejorar.
3. Al terminar, apagar el registro: ocupa mucho lugar.

Qué conviene fotografiar:
- **Cantidad:** la primera red usó unas 20 escenas. Más escenas distintas ayudan más que muchas fotos del mismo lugar.
- **Variedad:** los tres lentes, de día y de noche, texturas finas (piedras, hojas, tela), cielo, paredes lisas y luces.
- **Pulso:** apoyar el teléfono. Si se mueve, las tomas no se alinean y la imagen de referencia queda con ruido.

## 2. Copiar a la PC
```bash
adb pull /sdcard/Android/data/org.lineageos.ctwo.camera/files/bursts rafagas
```
Son fotos tuyas completas: no las publiques.

## 3. Preparar los datos
Elegí unas 6 fotos variadas para validar. La red no las ve nunca, y por eso sirven para medirla. Se indican por el nombre de su carpeta:
```bash
mkdir red && cd red
```
```bash
bash RUTA_DEL_REPO/tools/net/prepare.sh ../rafagas ID_1 ID_2 ID_3 ID_4 ID_5 ID_6
```
Crea `d/` (para entrenar) y `v/` (para validar).

## 4. Entrenar
```bash
DEV=CUDA python3 RUTA_DEL_REPO/tools/net/train.py 14000 red.safetensors
```
Cada 500 pasos muestra cuánto ruido queda. Ese número sube y baja porque depende de las fotos que tocaron: importa la tendencia. Guarda la red cada 2000 pasos.

## 5. Medir
```bash
DEV=CUDA python3 RUTA_DEL_REPO/tools/net/validate.py red.safetensors
```
Usa ruido real, de las fotos reservadas. Dos números por foto:
- **Error que queda** (`of the error left`): 1 es como no hacer nada, 0 es perfecto.
- **Sesgo** (`bias`): cuánto aclara u oscurece. Conviene que quede cerca de 0 %.

Comparalo con la red que ya trae la app. Si no la supera en tus fotos, no la cambies.

## 6. Pasarla a la cámara
```bash
DEV=CUDA python3 RUTA_DEL_REPO/tools/net/pack.py red.safetensors RUTA_DEL_REPO/assets/clean.net
```
Convierte la red a enteros, que es lo que acepta esta NPU. Después se compila la app y se instala. La primera foto tarda cerca de un segundo más, porque el teléfono prepara la red y la guarda.

## Cómo aprende
1. Cada ráfaga se une y se achica a la mitad. Así queda una imagen casi sin ruido, que hace de respuesta correcta.
2. Se le agrega ruido con el modelo del sensor, en distintas cantidades.
3. La red intenta adivinar el ruido agregado y se corrige con cada error.

Aprende a quitar ruido, no a inventar detalle. No usa tus elecciones entre la foto original y la mejorada: eso lo aprende otra parte, en el teléfono ([cómo se mejoran las fotos](mejora.es.md)).
