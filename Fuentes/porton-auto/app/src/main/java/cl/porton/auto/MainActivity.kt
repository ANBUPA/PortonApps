package cl.porton.auto

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import cl.porton.auto.databinding.ActivityMainBinding
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding

    private val requestBasic = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { askBackgroundLocation() }

    private val requestBackground = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            toast("Sin ubicación en segundo plano la app solo funciona abierta")
        }
        refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        loadConfigIntoFields()

        b.btnHomeHere.setOnClickListener { fillWithCurrentLocation(b.etHomeLat, b.etHomeLng) }
        b.btnInHere.setOnClickListener { fillWithCurrentLocation(b.etInLat, b.etInLng) }
        b.btnOutHere.setOnClickListener { fillWithCurrentLocation(b.etOutLat, b.etOutLng) }

        b.btnPerms.setOnClickListener { askPermissions() }
        b.btnBattery.setOnClickListener { openBatterySettings() }
        b.btnSave.setOnClickListener { save() }

        b.btnTestIn.setOnClickListener {
            GateService.callGate(this, Store.GATE_IN, "prueba manual", force = true)
            refresh()
        }
        b.btnTestOut.setOnClickListener {
            GateService.callGate(this, Store.GATE_OUT, "prueba manual", force = true)
            refresh()
        }

        b.btnSimInside.setOnClickListener {
            Store.setInside(this, true)
            Store.clearGraces(this)
            Store.log(this, "Estado forzado a ADENTRO")
            refresh()
        }
        b.btnSimOutside.setOnClickListener {
            Store.setInside(this, false)
            Store.clearGraces(this)
            Store.log(this, "Estado forzado a AFUERA")
            refresh()
        }

        b.btnClearLog.setOnClickListener {
            Store.clearLog(this)
            refresh()
        }

        b.swEnabled.setOnCheckedChangeListener { _, checked ->
            if (checked == Store.isEnabled(this)) return@setOnCheckedChangeListener
            Store.setEnabled(this, checked)
            if (checked) {
                Geofences.register(this, onError = { toast("Error: $it") })
                GateService.start(this)
            } else {
                Geofences.unregister(this)
                GateService.stop(this)
            }
            refresh()
        }

        if (!hasFineLocation()) {
            askPermissions()
        } else if (Store.isEnabled(this)) {
            // Las geocercas se pierden si se apagó la ubicación del teléfono o se
            // borraron los datos de Play Services. Abrir la app las repone, pero
            // solo si hace falta: registrar estando dentro del radio de un portón
            // hace que Android no avise la entrada a ese portón.
            if (Store.registrationStale(this)) {
                Geofences.register(this)
            }
            GateService.start(this)
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    // ------------------------------------------------------------------

    private fun loadConfigIntoFields() {
        if (Store.homeLat(this) != 0.0) {
            b.etHomeLat.setText(Store.homeLat(this).toString())
            b.etHomeLng.setText(Store.homeLng(this).toString())
        }
        if (Store.inLat(this) != 0.0) {
            b.etInLat.setText(Store.inLat(this).toString())
            b.etInLng.setText(Store.inLng(this).toString())
        }
        if (Store.outLat(this) != 0.0) {
            b.etOutLat.setText(Store.outLat(this).toString())
            b.etOutLng.setText(Store.outLng(this).toString())
        }
        b.etHomeRadius.setText(Store.homeRadius(this).toInt().toString())
        b.etParkedRadius.setText(Store.parkedRadius(this).toInt().toString())
        b.etInRadius.setText(Store.inRadius(this).toInt().toString())
        b.etOutRadius.setText(Store.outRadius(this).toInt().toString())
        b.etInPhone.setText(Store.inPhone(this))
        b.etOutPhone.setText(Store.outPhone(this))
        b.etOutTrigger.setText(Store.outTriggerMeters(this).toInt().toString())
        b.etCooldown.setText(Store.cooldownSeconds(this).toString())
        b.swEnabled.isChecked = Store.isEnabled(this)
    }

    private fun save() {
        val homeLat = b.etHomeLat.d() ?: return toast("Falta la latitud de la casa")
        val homeLng = b.etHomeLng.d() ?: return toast("Falta la longitud de la casa")
        val inLat = b.etInLat.d() ?: return toast("Falta la latitud del portón de entrada")
        val inLng = b.etInLng.d() ?: return toast("Falta la longitud del portón de entrada")
        val outLat = b.etOutLat.d() ?: return toast("Falta la latitud del portón de salida")
        val outLng = b.etOutLng.d() ?: return toast("Falta la longitud del portón de salida")
        val inPhone = b.etInPhone.text.toString().trim()
        val outPhone = b.etOutPhone.text.toString().trim()
        if (inPhone.isBlank() || outPhone.isBlank()) return toast("Faltan los números de teléfono")

        val parkedRadius = b.etParkedRadius.f() ?: 60f
        val homeRadius = b.etHomeRadius.f() ?: 300f
        val inRadius = b.etInRadius.f() ?: 150f
        val outRadius = b.etOutRadius.f() ?: 150f

        Store.saveConfig(
            this,
            homeLat, homeLng, homeRadius.coerceAtLeast(100f), parkedRadius.coerceAtLeast(30f),
            inLat, inLng, inRadius.coerceAtLeast(100f), inPhone,
            outLat, outLng, outRadius.coerceAtLeast(100f), outPhone,
            (b.etOutTrigger.f() ?: 60f).coerceAtLeast(20f),
            (b.etCooldown.f() ?: 120f).toInt().coerceAtLeast(20)
        )

        if (inRadius < 100f || outRadius < 100f || homeRadius < 100f) {
            toast("Los radios menores a 100 m no son confiables: se ajustaron a 100 m")
        }

        Store.setEnabled(this, true)
        b.swEnabled.isChecked = true
        Geofences.register(this, onError = { toast("Error: $it") })
        GateService.start(this)
        Store.log(this, "Configuración guardada")
        refresh()

        warnAboutGeometry(homeLat, homeLng, inLat, inLng, outLat, outLng, outRadius, parkedRadius)
    }

    /**
     * Avisos de geometría. Es más barato enterarse acá que descubrirlo
     * manejando: si el portón de salida encierra tu estacionamiento, la
     * geocerca nunca va a generar un evento de ENTRADA y todo depende del
     * vigía de distancia.
     */
    private fun warnAboutGeometry(
        homeLat: Double, homeLng: Double,
        inLat: Double, inLng: Double,
        outLat: Double, outLng: Double,
        outRadius: Float, parkedRadius: Float
    ) {
        val avisos = mutableListOf<String>()

        val homeToOut = meters(homeLat, homeLng, outLat, outLng)
        if (homeToOut < outRadius.coerceAtLeast(100f)) {
            avisos.add(
                "Tu casa queda dentro de la geocerca del portón de salida " +
                    "(${homeToOut.toInt()} m). La salida va a depender del vigía de " +
                    "distancia, no de la geocerca. Funciona, pero revisa el registro " +
                    "las primeras veces."
            )
        }
        if (homeToOut < parkedRadius) {
            avisos.add(
                "El portón de salida está dentro del radio de tu casa " +
                    "(${parkedRadius.toInt()} m). Baja ese radio a 40 m o el vigía " +
                    "nunca se va a armar."
            )
        }

        val gateToGate = meters(inLat, inLng, outLat, outLng)
        if (gateToGate < 40f) {
            avisos.add(
                "Los dos portones están a ${gateToGate.toInt()} m uno del otro: " +
                    "para la app son el mismo punto. Lo que los distingue es el " +
                    "estado ADENTRO/AFUERA, así que igual funciona."
            )
        }

        val homeToIn = meters(homeLat, homeLng, inLat, inLng)
        if (homeToIn > Store.homeRadius(this)) {
            avisos.add(
                "El portón de entrada (${homeToIn.toInt()} m) queda fuera de la zona " +
                    "del condominio (${Store.homeRadius(this).toInt()} m). Sube ese " +
                    "radio a unos ${(homeToIn * 1.5).toInt()} m."
            )
        }

        if (avisos.isEmpty()) {
            toast("Guardado y activo")
            askWhereIAmNow()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Guardado, con observaciones")
            .setMessage(avisos.joinToString("\n\n• ", prefix = "• "))
            .setPositiveButton("Entendido") { _, _ -> askWhereIAmNow() }
            .setCancelable(false)
            .show()
    }

    /** El estado inicial importa: define si la próxima llamada es de entrada o de salida. */
    private fun askWhereIAmNow() {
        AlertDialog.Builder(this)
            .setTitle("¿Dónde estás ahora?")
            .setMessage("Para partir con el estado correcto.")
            .setPositiveButton("En mi casa") { _, _ ->
                Store.setInside(this, true)
                Store.log(this, "Estado inicial: ADENTRO")
                refresh()
            }
            .setNegativeButton("Afuera") { _, _ ->
                Store.setInside(this, false)
                Store.log(this, "Estado inicial: AFUERA")
                refresh()
            }
            .setCancelable(false)
            .show()
    }

    private fun meters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Float {
        val out = FloatArray(1)
        android.location.Location.distanceBetween(lat1, lng1, lat2, lng2, out)
        return out[0]
    }

    private fun refresh() {
        val state = if (Store.isInside(this)) "ADENTRO del condominio" else "AFUERA"
        val armed = Store.watchGate(this)
            ?.let { " · vigía de ${Caller.label(it).lowercase()} activo" } ?: ""
        val perms = buildString {
            if (!hasFineLocation()) append(" · falta ubicación")
            if (!hasBackgroundLocation()) append(" · falta ubicación 24/7")
            if (!hasCallPhone()) append(" · falta teléfono")
        }
        b.tvState.text = "Estado: $state$armed$perms"
        b.tvLog.text = Store.readLog(this).ifBlank { "Sin eventos todavía" }
    }

    // ------------------------------------------------------------------
    // Permisos
    // ------------------------------------------------------------------

    private fun hasFineLocation() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED

    private fun hasBackgroundLocation(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        return ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_BACKGROUND_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasCallPhone() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.CALL_PHONE
    ) == PackageManager.PERMISSION_GRANTED

    private fun askPermissions() {
        val list = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.CALL_PHONE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        requestBasic.launch(list.toTypedArray())
    }

    private fun askBackgroundLocation() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return refresh()
        if (hasBackgroundLocation()) return refresh()
        if (!hasFineLocation()) return refresh()

        AlertDialog.Builder(this)
            .setTitle("Ubicación todo el tiempo")
            .setMessage(
                "Android pide este permiso por separado. En la pantalla siguiente " +
                    "elige \"Permitir todo el tiempo\": sin eso el portón no se abre " +
                    "si el teléfono está bloqueado en el bolsillo."
            )
            .setPositiveButton("Continuar") { _, _ ->
                requestBackground.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
            .setNegativeButton("Después", null)
            .show()
    }

    @SuppressLint("BatteryLife")
    private fun openBatterySettings() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            return toast("Ya está exenta de optimización de batería")
        }
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    // ------------------------------------------------------------------
    // Ubicación actual
    // ------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun fillWithCurrentLocation(latField: EditText, lngField: EditText) {
        if (!hasFineLocation()) {
            askPermissions()
            return toast("Primero concede el permiso de ubicación")
        }
        toast("Buscando ubicación…")
        val fused = LocationServices.getFusedLocationProviderClient(this)
        fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, CancellationTokenSource().token)
            .addOnSuccessListener { loc ->
                if (loc == null) return@addOnSuccessListener toast("No se pudo obtener la ubicación, intenta al aire libre")
                latField.setText(loc.latitude.toString())
                lngField.setText(loc.longitude.toString())
                toast("Precisión: ±${loc.accuracy.toInt()} m")
            }
            .addOnFailureListener { toast("Error de ubicación: ${it.message}") }
    }

    // ------------------------------------------------------------------

    private fun EditText.d(): Double? = text.toString().trim().replace(",", ".").toDoubleOrNull()
    private fun EditText.f(): Float? = text.toString().trim().replace(",", ".").toFloatOrNull()

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
