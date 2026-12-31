# Cómo se mejoran las fotos

[In English](improvement.md)

## Resumen
Hoy la imagen la procesan cuentas clásicas, no una red neuronal. Una parte chica sí aprende: decide si te conviene la mejorada o la de la cámara, a partir de lo que elegís. Todo pasa dentro del teléfono.

## Los pasos
1. **Captura.** Al disparar se guardan la foto normal de la cámara y 8 tomas RAW seguidas. La foto normal ya queda en la galería.
2. **Cola** (`Later`, `ImproveService`). En "Ya" empieza sola; en "Después" espera a que lo pidas. Va de a una foto, con la mitad de los núcleos, y frena si estás sacando o grabando, si el teléfono está caliente o si queda menos de 15 % de batería sin cargar.
3. **Fusión** (`merge`, en `jni/raw.cpp`). Elige la toma más nítida, alinea las otras por bloques y las promedia. Lo que se movió no se mezcla.
4. **Revelado** (`develop`). Corrige sombreado y píxeles defectuosos, arma el color y limpia el ruido por tamaño de detalle. El ruido se mide en la propia foto y se limpia solo donde se notaría.
5. **Lente** (`unwarp`). Endereza el gran angular. La cámara no informa su deformación: se midió comparando con sus propias fotos.
6. **Color y luz** (`matchColor`). Se toman de la foto de la cámara, por zonas. Las tomas RAW aportan detalle y limpieza.
7. **Decisión** (`compare`, `Taste`). Se comparan las dos y queda una en la galería. La otra se guarda 30 días para que puedas cambiar.

## Qué decide la regla
Se mide la mejorada contra la de la cámara. Pasa si cumple una:

| Regla | Detalle | Grano | Luces recuperadas |
|---|---|---|---|
| Más detalle | más de 1,05× | | |
| Más limpia | más de 0,70× | menos de 0,80× | |
| Recupera cielo o luces quemadas | más de 0,60× | | más de 1,5 % de la foto |

## Qué aprende
En "Fotos para mejorar", **Comparar** muestra las dos y elegís una. Cada elección guarda siete números y ninguna imagen: detalle, grano, luces recuperadas, ISO, si fue con 0,5×, si fue con 3×, y uno fijo. También guarda lo que había dicho la regla.

Con eso se ajusta una regresión logística que parte de la regla. Una elección la mueve poco; varias parecidas la cambian para fotos de ese tipo. Guarda las últimas 300 y se borra con "Olvidar lo aprendido".

Aciertos en una simulación, según cuántas elecciones se hicieron:

| Gusto simulado | 0 | 5 | 15 | 40 |
|---|---|---|---|---|
| Siempre la original con 0,5× | 76 % | 89 % | 93 % | 100 % |
| Siempre la mejorada con ISO alto | 88 % | 88 % | 93 % | 96 % |
| Siempre la mejorada | 63 % | 92 % | 100 % | 100 % |
| Al azar | 52 % | 53 % | 50 % | 48 % |

Son gustos inventados y muy definidos. Con una persona real va a acertar menos.

No aprende a procesar mejor la imagen: elegir entre dos fotos dice cuál gusta más, no qué corregir.

## Redes neuronales: lo que se probó
Se probó [NAFNet](https://github.com/megvii-research/NAFNet) (ancho 32, entrenada para quitar ruido) con LiteRT 2.5.0, en cuadros de 256×256. No está incluida en la app.

| Dónde | Tiempo por cuadro | Resultado |
|---|---|---|
| CPU | 677 ms | Correcto |
| GPU, 32 bits | 131 ms | Igual a la CPU |
| GPU, 16 bits | 69 ms | Inválido: la red se desborda |

- Una foto de 12 MP lleva unos 300 cuadros: cerca de 40 segundos en la GPU.
- En cuatro fotos con luz, aplicada después de nuestro revelado, dejó menos grano pero perdió entre dos tercios y tres cuartos del detalle. Por eso no se usa.
- Falta probarla de noche, donde hay más ruido y puede convenir.
- La NPU todavía no funciona desde la app. Se intentó con ONNX Runtime 1.22 y QNN 2.33; el teléfono trae QNN 2.20.

## Qué se podría entrenar
- **En el teléfono:** la fuerza de la limpieza y del realce según tus elecciones, con el mismo método.
- **En una PC:** una red chica para estos sensores, con pares de una toma RAW sola y la fusión de muchas. Las ráfagas se conservan si se activa el registro de diagnóstico.
