package cl.porton.auto

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.TelecomManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Coloca la llamada al portón. Vive fuera del servicio para poder usarse también
 * desde la pantalla cuando el servicio no se puede iniciar (por ejemplo, sin
 * permiso de ubicación todavía).
 */
object Caller {

    const val CHANNEL_ALERTS = "porton_alerts"
    private const val NOTIF_FALLBACK = 43

    enum class Result { CALLED, NOTIFIED, SKIPPED }

    /**
     * @param auto true si la disparó una geocerca o el vigía (no un botón).
     * @return CALLED si la llamada salió sola, NOTIFIED si se dejó un aviso para
     *   tocar, SKIPPED si no se hizo nada (sin número o en cooldown).
     */
    fun call(ctx: Context, gate: String, reason: String, force: Boolean, auto: Boolean): Result {
        val phone = Store.phoneFor(ctx, gate).trim()
        val label = label(gate)

        if (phone.isBlank()) {
            Store.log(ctx, "$label: no hay número configurado")
            return Result.SKIPPED
        }

        if (!force && Store.isInCooldown(ctx, gate)) {
            Store.log(ctx, "$label: dentro del cooldown, no se repite la llamada")
            return Result.SKIPPED
        }

        // Cooldown y estado se marcan antes de llamar: si el aviso o la llamada se
        // repiten por un rebote de geocerca, igual queremos frenarlos.
        Store.markCalled(ctx, gate)
        if (auto) {
            if (gate == Store.GATE_IN) Store.markAutoEntry(ctx) else Store.markAutoExit(ctx)
        }

        if (!hasCallPermission(ctx)) {
            Store.log(ctx, "$label: falta el permiso de teléfono, aviso en pantalla")
            notifyTapToCall(ctx, phone, label, canCallDirectly = false)
            return Result.NOTIFIED
        }

        // Intento 1: TelecomManager. Es el camino que funciona desde segundo plano
        // porque no necesita abrir una Activity de nuestra app.
        if (placeCallViaTelecom(ctx, phone)) {
            Store.log(ctx, "$label: llamando a $phone ($reason)")
            return Result.CALLED
        }

        // Intento 2: intent de llamada directa.
        if (placeCallViaIntent(ctx, phone)) {
            Store.log(ctx, "$label: llamando a $phone vía intent ($reason)")
            return Result.CALLED
        }

        // Intento 3: notificación a pantalla completa para que toques una vez.
        Store.log(ctx, "$label: no se pudo llamar automáticamente, aviso en pantalla")
        notifyTapToCall(ctx, phone, label, canCallDirectly = true)
        return Result.NOTIFIED
    }

    fun label(gate: String) = if (gate == Store.GATE_IN) "ENTRADA" else "SALIDA"

    private fun hasCallPermission(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun placeCallViaTelecom(ctx: Context, phone: String): Boolean = try {
        val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        tm.placeCall(Uri.fromParts("tel", phone, null), Bundle())
        true
    } catch (e: Exception) {
        Store.log(ctx, "TelecomManager falló: ${e.message}")
        false
    }

    private fun placeCallViaIntent(ctx: Context, phone: String): Boolean = try {
        val intent = Intent(Intent.ACTION_CALL, Uri.fromParts("tel", phone, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
        true
    } catch (e: Exception) {
        Store.log(ctx, "Intent de llamada falló: ${e.message}")
        false
    }

    fun createChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        notifManager(ctx).createNotificationChannel(
            NotificationChannel(CHANNEL_ALERTS, "Avisos de llamada", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    /**
     * Sin permiso CALL_PHONE, ACTION_CALL fallaría al tocar la notificación:
     * en ese caso se abre el marcador con el número listo (ACTION_DIAL).
     */
    private fun notifyTapToCall(ctx: Context, phone: String, label: String, canCallDirectly: Boolean) {
        createChannel(ctx)
        val action = if (canCallDirectly) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val dial = PendingIntent.getActivity(
            ctx, 70,
            Intent(action, Uri.fromParts("tel", phone, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(ctx, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_gate)
            .setContentTitle("Portón de $label")
            .setContentText("Toca para llamar a $phone")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setContentIntent(dial)
            .setFullScreenIntent(dial, true)
            .build()

        try {
            notifManager(ctx).notify(NOTIF_FALLBACK, notif)
        } catch (e: SecurityException) {
            Store.log(ctx, "No se pudo mostrar el aviso: faltan permisos de notificación")
        }
    }

    private fun notifManager(ctx: Context) =
        ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
}
