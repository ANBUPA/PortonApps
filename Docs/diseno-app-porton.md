# Portón Auto — decisiones de diseño

App Android (Kotlin, `cl.porton.auto`) que llama sola al número que abre el
portón al acercarse. Dos portones separados, cada uno con su número.

## Decisiones clave

**Geofencing en vez de polling adaptativo.** La idea original era pedir
ubicación cada 5–10 min acortando el intervalo al acercarse. Android ya trae la
API de Geofencing: el sistema vigila el punto y despierta la app al cruzar el
borde, usando wifi/antenas/acelerómetro antes del GPS. Mucho menos batería y más
confiable que un timer propio.

**Radio mínimo realista: 100–150 m, no 10 m.** Las geocercas no son precisas a
10 m. El efecto secundario es favorable: el portón ya está abierto al llegar.

**El estado, no la ubicación, distingue entrada de salida.** Los dos portones y
la casa están en el mismo barrio. Se mantiene un estado ADENTRO/AFUERA con
cuatro geocercas:

| Geocerca | Centro | Radio | Efecto |
|---|---|---|---|
| `home_zone` | casa | 300 m | salir → AFUERA |
| `parked_zone` | casa | 60 m | entrar → ADENTRO; salir → arma vigía |
| `gate_in` | portón entrada | 150 m | entrar + AFUERA → llamar entrada |
| `gate_out` | portón salida | 150 m | entrar + ADENTRO → llamar salida |

Entrar a `home_zone` **no** marca ADENTRO: esa zona es más grande que la del
portón, así que se cruza antes y bloquearía la llamada de entrada.

**Vigía de salida.** Si el portón de salida encierra el estacionamiento, el auto
ya está dentro de `gate_out` y nunca hay evento de ENTRADA. Al salir de
`parked_zone` arranca seguimiento de alta precisión cada 8 s y llama bajo los
X m **y acercándose** (la distancia debe bajar ≥3 m entre lecturas). Se apaga a
los 12 min o al colocar la llamada.

**Llamada en segundo plano: tres caminos en cascada.**
1. `TelecomManager.placeCall()` — el que funciona sin abrir Activity propia.
2. `Intent.ACTION_CALL` con `FLAG_ACTIVITY_NEW_TASK`.
3. Notificación a pantalla completa para abrir con un toque.

Las geocercas tienen exención explícita para iniciar un foreground service desde
segundo plano en Android 12+.

## Riesgos conocidos

- OEMs agresivos (Xiaomi, Huawei, Oppo, Samsung) matan el proceso: hay que fijar
  la app y quitar la optimización de batería.
- Las geocercas se pierden al reiniciar; se re-registran con `BootReceiver`.
- Si el portón exige un tono DTMF o cierta duración de llamada, esto no basta.

## Estado

Código fuente completo entregado (ZIP, 18-11-2026) con workflow de GitHub
Actions para compilar el APK sin Android Studio. Pendiente: compilar, instalar y
calibrar en terreno.
