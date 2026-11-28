package de.onur.aquarea.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator

/**
 * Einstieg für Android Auto (Kategorie „IoT“). Die App wird per Sideload installiert,
 * daher wird jeder Host akzeptiert (Android Auto selbst prüft die Quelle über den Entwicklermodus).
 */
class LwpCarAppService : CarAppService() {
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    override fun onCreateSession(): Session = object : Session() {
        override fun onCreateScreen(intent: Intent): Screen = HomeScreen(carContext)
    }
}
