package de.onur.aquarea.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator
import de.onur.aquarea.BuildConfig

/**
 * Einstieg für Android Auto (Kategorie „IoT“). Die Sideload-Variante akzeptiert jeden Host,
 * die Play-Variante nur die bekannten Hosts (Android Auto, Automotive) aus der Car App Library.
 */
class LwpCarAppService : CarAppService() {
    override fun createHostValidator(): HostValidator =
        if (!BuildConfig.STRICT_CAR_HOSTS) HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        else HostValidator.Builder(applicationContext)
            .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
            .build()

    override fun onCreateSession(): Session = object : Session() {
        override fun onCreateScreen(intent: Intent): Screen = HomeScreen(carContext)
    }
}
