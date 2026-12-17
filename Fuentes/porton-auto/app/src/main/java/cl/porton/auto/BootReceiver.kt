package cl.porton.auto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Las geocercas NO sobreviven un reinicio del teléfono: hay que volver a
 * registrarlas. Sin esto, la app deja de funcionar silenciosamente después
 * de apagar y prender el equipo.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!Store.isEnabled(context)) return

        Store.log(context, "Reinicio detectado: reactivando")
        GateService.start(context)

        // El registro es asíncrono: goAsync() mantiene vivo el proceso hasta que
        // Play Services confirme, en vez de cortarlo al salir de onReceive.
        val pending = goAsync()
        Geofences.register(context, onDone = { pending.finish() })
    }
}
