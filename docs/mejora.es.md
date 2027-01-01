# Cómo se mejoran las fotos

[In English](improvement.md)

## Resumen
Cuentas clásicas unen y revelan la imagen, y una red neuronal propia y chica le quita el ruido en la NPU. Otra parte aprende de vos: decide si te conviene la mejorada o la de la cámara, a partir de lo que elegís. Todo pasa dentro del teléfono.

## Los pasos
1. **Captura.** Al disparar se guardan la foto normal de la cámara y 8 tomas RAW seguidas. La foto normal ya queda en la galería.
2. **Cola** (`Later`, `ImproveService`). En "Ya" empieza sola; en "Después" espera a que lo pidas. Va de a una foto, con la mitad de los núcleos, y frena si estás sacando o grabando, si el teléfono está caliente o si queda menos de 15 % de batería sin cargar.
3. **Fusión** (`merge`, en `jni/raw.cpp`). Elige la toma más nítida, alinea las otras por bloques y las promedia. Lo que se movió no se mezcla.
4. **Red** (`jni/npu.cpp`). Quita en la NPU el ruido de la fusión, en cerca de un segundo. Antes se corrigen los píxeles defectuosos. Sin NPU este paso se saltea y limpia solo el siguiente. El DNG conserva la fusión sin tocar.
5. **Revelado** (`develop`). Corrige sombreado y píxeles defectuosos, arma el color y limpia el ruido por tamaño de detalle. El ruido se mide en la propia foto y se limpia solo donde se notaría.
6. **Lente** (`unwarp`). Endereza el gran angular. La cámara no informa su deformación: se midió comparando con sus propias fotos.
7. **Color y luz** (`matchColor`). Se toman de la foto de la cámara, por zonas. Las tomas RAW aportan detalle y limpieza.
8. **Decisión** (`compare`, `Taste`). Se comparan las dos y queda una en la galería. La otra se guarda 30 días para que puedas cambiar.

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

## La red
Es una U-Net chica: 750.000 parámetros, 18 operaciones, 760 KB. Se entrenó desde cero para estos sensores, con unas 20 escenas ([cómo entrenarla](entrenar.es.md)). Recibe la fusión RAW en cuadros de 512×512 y cuánto ruido esperar en cada lugar, y devuelve el ruido. Se deja a propósito una décima parte: un poco de grano se ve mejor que nada.

**Ruido real**, en seis ráfagas que nunca vio: en promedio deja el 11 % del error debido al ruido (6 % en la mejor, 18 % en la peor).

**Contra la foto de la cámara**, al anochecer, con la misma medida que usa la regla:

| Lente | Foto | Detalle, antes | Detalle, con la red | Grano, antes | Grano, con la red |
|---|---|---|---|---|---|
| 1× | Piedras | 0,66× | 1,48× | 0,38× | 0,24× |
| 1× | Pared | 1,03× | 1,46× | 0,45× | 0,75× |
| 3× | Manguera | 0,70× | 1,23× | 0,25× | 0,25× |
| 0,5× | Suelo | 1,59× | 1,47× | 0,99× | 0,52× |
| 0,5× | Suelo | 1,06× | 1,45× | 0,65× | 0,74× |

En escenas muy oscuras muchas veces sigue ganando la foto de la cámara, y la regla la conserva.

**Tiempo** para 12 MP: cerca de 1,2 s en la NPU, y 1,1 s más la primera vez, mientras el teléfono compila la red.

### Qué necesita la NPU
- Usa QNN 2.20, que viene en el firmware, por su interfaz en C. La app no incluye bibliotecas de Qualcomm.
- La ROM tiene que dejar que las apps lean esas bibliotecas: `same_process_hal_file` en el árbol del dispositivo.
- Esta versión rechazó nuestras redes en coma flotante: los pesos son de 8 bits y las activaciones de 16.

### También se probó
[NAFNet](https://github.com/megvii-research/NAFNet) (ancho 32) con LiteRT 2.5.0 tarda 131 ms por cuadro de 256×256 en la GPU, cerca de 40 segundos por foto, y perdió entre dos tercios y tres cuartos del detalle en cuatro fotos con luz. No se usa.

## Qué más se podría entrenar
- **Esta red, con más escenas.** Unas 20 son pocas.
- **En el teléfono:** la fuerza de la limpieza y del realce según tus elecciones.
