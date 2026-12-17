package cl.porton.auto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingEvent

/**
 * Máquina de estados. La clave del diseño: la ubicación sola no distingue
 * entrada de salida porque los dos portones y la casa están cerca. Lo que
 * distingue es el *contexto*: si venía de afuera o si estaba adentro.
 *
 *   entrar a APROXIMACIÓN -> si AFUERA, arma el vigía de entrada
 *   salir de APROXIMACIÓN -> desarma el vigía de entrada
 *   entrar a ZONA_CASA    -> si AFUERA, arma el vigía de entrada (por si la
 *                            zona de aproximación no avisó)
 *   salir de ZONA_CASA    -> estado = AFUERA  (y desarma el vigía de salida)
 *   entrar a ZONA_PARKED  -> estado = ADENTRO (llegué a la casa; desarma el vigía)
 *   salir de ZONA_PARKED  -> si ADENTRO, arma el vigía de salida
 *   entrar a PORTON_IN    -> si AFUERA, llamar al número de entrada y pasar a ADENTRO
 *   entrar a PORTON_OUT   -> si ADENTRO, llamar al número de salida y pasar a AFUERA
 *
 * Durante [Store.ENTRY_GRACE_MS] después de una entrada automática se ignoran
 * los eventos de salida: al entrar es normal rozar la geocerca del portón de salida.
 * Lo mismo al revés: durante [Store.EXIT_GRACE_MS] después de una salida
 * automática se ignora el portón de entrada.
 */
class GeofenceReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_GEOFENCE = "cl.porton.auto.GEOFENCE"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val event = GeofencingEvent.fromIntent(intent) ?: return

        if (event.hasError()) {
            Store.log(context, "Error de geocerca: código ${event.errorCode}")
            // GEOFENCE_NOT_AVAILABLE (1000): se apagó la ubicación y Android
            // borró las geocercas. La próxima vez que se abra la app las repone.
            if (event.errorCode == GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE) {
                Store.clearRegistered(context)
            }
            return
        }

        if (!Store.isEnabled(context)) return

        val transition = event.geofenceTransition
        val triggered = event.triggeringGeofences ?: return

        for (fence in triggered) {
            handle(context, fence.requestId, transition)
        }
    }

    private fun handle(ctx: Context, id: String, transition: Int) {
        val entering = transition == Geofence.GEOFENCE_TRANSITION_ENTER
        val exiting = transition == Geofence.GEOFENCE_TRANSITION_EXIT

        when (id) {
            Geofences.ID_APPROACH -> {
                if (entering) {
                    Store.log(ctx, "Entré a la zona de aproximación")
                    armEntryWatch(ctx)
                } else if (exiting) {
                    Store.log(ctx, "Salí de la zona de aproximación")
                    GateService.disarmWatch(ctx, Store.GATE_IN)
                }
            }

            Geofences.ID_HOME -> {
                if (exiting) {
                    Store.setInside(ctx, false)
                    GateService.disarmWatch(ctx, Store.GATE_OUT)
                    Store.log(ctx, "Salí de la zona del condominio -> estado AFUERA")
                } else if (entering) {
                    // No cambiamos el estado aquí: esta zona es más grande que la
                    // del portón, así que se cruza ANTES de llegar al portón y
                    // marcarse como ADENTRO bloquearía la llamada de entrada.
                    Store.log(ctx, "Entré a la zona del condominio")
                    armEntryWatch(ctx)
                }
            }

            Geofences.ID_PARKED -> {
                if (entering) {
                    Store.setInside(ctx, true)
                    GateService.disarmWatch(ctx)
                    Store.log(ctx, "Llegué a la casa -> estado ADENTRO")
                } else if (exiting && Store.isInside(ctx)) {
                    if (Store.inEntryGrace(ctx)) {
                        Store.log(ctx, "Salí de la zona de la casa recién entrando: no armo vigía")
                        return
                    }
                    Store.log(ctx, "Me alejo de la casa estando adentro -> armo vigía de salida")
                    GateService.armWatch(ctx, Store.GATE_OUT)
                }
            }

            Geofences.ID_GATE_IN -> {
                if (!entering) return
                if (Store.isInside(ctx)) {
                    Store.log(ctx, "Pasé por el portón de entrada pero ya estaba adentro: ignoro")
                    return
                }
                if (Store.inExitGrace(ctx)) {
                    Store.log(ctx, "Pasé por el portón de entrada recién saliendo: ignoro")
                    return
                }
                // auto = true: si la llamada sale, el estado pasa a ADENTRO aunque
                // la geocerca chica de la casa no alcance a detectar la llegada.
                GateService.callGate(ctx, Store.GATE_IN, "geocerca de entrada", auto = true)
            }

            Geofences.ID_GATE_OUT -> {
                if (!entering) return
                if (!Store.isInside(ctx)) {
                    Store.log(ctx, "Pasé por el portón de salida viniendo de afuera: ignoro")
                    return
                }
                if (Store.inEntryGrace(ctx)) {
                    Store.log(ctx, "Pasé por el portón de salida recién entrando: ignoro")
                    return
                }
                GateService.callGate(ctx, Store.GATE_OUT, "geocerca de salida", auto = true)
            }
        }
    }

    /** Arma el vigía de entrada si corresponde: solo AFUERA y no recién saliendo. */
    private fun armEntryWatch(ctx: Context) {
        if (Store.isInside(ctx)) return
        if (Store.inExitGrace(ctx)) {
            Store.log(ctx, "Recién salí: no armo vigía de entrada")
            return
        }
        Store.log(ctx, "Vengo de afuera -> armo vigía de entrada")
        GateService.armWatch(ctx, Store.GATE_IN)
    }
}
