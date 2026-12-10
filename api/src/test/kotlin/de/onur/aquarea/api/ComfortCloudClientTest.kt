package de.onur.aquarea.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.time.LocalDateTime
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ComfortCloudClientTest {

    private lateinit var server: MockWebServer
    private val requests = mutableListOf<RecordedRequest>()

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val path = request.path!!
                return when {
                    path.startsWith("/authorize?") ->
                        MockResponse().setResponseCode(302).setHeader("Location", "/u/login?state=STATE123")
                    path.startsWith("/u/login") ->
                        MockResponse().setResponseCode(200).addHeader("Set-Cookie", "_csrf=CSRF1; Path=/").setBody("<html/>")
                    path == "/usernamepassword/login" -> MockResponse().setBody(
                        """<form><input type="hidden" name="wa" value="wsignin1.0"><input type="hidden" name="wresult" value="R"><input type="hidden" name="wctx" value="C"></form>"""
                    )
                    path == "/login/callback" ->
                        MockResponse().setResponseCode(302).setHeader("Location", "/authorize/resume?state=X")
                    path.startsWith("/authorize/resume") -> MockResponse().setResponseCode(302)
                        .setHeader("Location", "${ComfortCloudClient.REDIRECT_URI}?code=CODE42&state=X")
                    path == "/oauth/token" -> MockResponse().setBody(
                        """{"access_token":"AT","refresh_token":"RT","expires_in":86400,"scope":"openid offline_access"}"""
                    )
                    path == "/auth/v2/login" -> MockResponse().setBody("""{"clientId":"CID"}""")
                    path == "/device/group" -> MockResponse().setBody(
                        """{"groupList":[{"deviceList":[
                            {"deviceGuid":"AC1","deviceName":"Klima","deviceType":"1"},
                            {"deviceGuid":"HP1","deviceName":"Wärmepumpe","deviceType":"2"}]}]}"""
                    )
                    path == "/remote/v1/app/common/transfer" -> MockResponse().setBody(STATUS_JSON)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @AfterTest
    fun tearDown() = server.shutdown()

    private fun client(store: SessionStore = InMemorySessionStore()) = ComfortCloudClient(
        store = store,
        credentials = { "a@b.de" to "pw" },
        installedAppVersion = { "4.5.1 (1234)" },
        baseAuth = server.url("/").toString().trimEnd('/'),
        baseAcc = server.url("/").toString().trimEnd('/'),
    )

    @Test
    fun `api key matches the python reference implementation`() {
        val key = ComfortCloudClient.apiKey(LocalDateTime.of(2026, 11, 24, 15, 30, 0), "abc.def")
        assertEquals("707249abecfc107cbcd27c651fc2c81ff44da933e7ef551ccbb642aee19705007e3", key)
    }

    @Test
    fun `login runs the full auth0 flow and stores the session`() {
        val store = InMemorySessionStore()
        val session = client(store).login("a@b.de", "pw")
        assertEquals("AT", session.accessToken)
        assertEquals("RT", session.refreshToken)
        assertEquals("CID", session.clientId)
        assertEquals(session, store.load())

        val login = requests.first { it.path == "/usernamepassword/login" }
        val body = Json.parseToJsonElement(login.body.readUtf8()).jsonObject
        assertEquals("\"CSRF1\"", body["_csrf"].toString())
        assertEquals("\"STATE123\"", body["state"].toString())

        val callback = requests.first { it.path == "/login/callback" }.body.readUtf8()
        assertTrue("wresult=R" in callback)

        val token = Json.parseToJsonElement(requests.first { it.path == "/oauth/token" }.body.readUtf8()).jsonObject
        assertEquals("\"CODE42\"", token["code"].toString())

        val acc = requests.first { it.path == "/auth/v2/login" }
        assertEquals("4.5.1", acc.getHeader("X-APP-VERSION"))
        assertNull(acc.getHeader("X-Client-Id"))
    }

    @Test
    fun `lists only heat pumps and parses their status`() {
        val c = client()
        val pumps = c.heatPumps() // meldet sich dabei automatisch an
        assertEquals(listOf(HeatPump("HP1", "Wärmepumpe")), pumps)
        assertEquals("CID", requests.last { it.path == "/device/group" }.getHeader("X-Client-Id"))

        val s = c.status(pumps.single())
        assertTrue(s.on)
        assertEquals(Mode.HEAT, s.mode)
        assertEquals(Direction.WATER, s.direction)
        assertEquals(4, s.outdoorTemperature)
        assertEquals(1, s.zones.size)
        assertEquals(21, s.zones[0].temperatureNow)
        assertEquals(22, s.zones[0].heatSet)
        assertFalse(s.zones[0].isOffset)
        assertNull(s.zones[0].coolSet) // 126 = ungültig
        assertEquals(48, s.tank?.temperatureNow)
        assertEquals(50, s.tank?.heatSet)

        val transfer = Json.parseToJsonElement(requests.last { it.path == "/remote/v1/app/common/transfer" }.body.readUtf8())
        assertEquals("\"/remote/v1/api/devices?gwid=HP1&deviceDirect=1\"", transfer.jsonObject["apiName"].toString())
        val transferRequest = requests.last { it.path == "/remote/v1/app/common/transfer" }
        assertEquals("application/json", transferRequest.getHeader("Content-Type"))
        assertEquals("CID", transferRequest.getHeader("X-Client-Id"))
    }

    @Test
    fun `parses hourly consumption and activity`() {
        val c = client()
        val json = Json.parseToJsonElement(
            """{"historyDataList":[
              {"dataTime":"2026112400","heatConsumption":0.8,"coolConsumption":null,"tankConsumption":0,"outdoorTemp":-3},
              {"dataTime":"2026112411","heatConsumption":0.15,"coolConsumption":0,"tankConsumption":1.05},
              {"dataTime":"2026112420","heatConsumption":-255,"coolConsumption":-255,"tankConsumption":-255,"outdoorTemp":-255}]}"""
        ).jsonObject
        val day = c.parseDayConsumption(java.time.LocalDate.of(2026, 11, 24), json)
        assertEquals(24, day.hours.size)
        assertEquals(0.8, day.hours[0].heat)
        assertEquals(1.05, day.hours[11].hotWater)
        assertEquals(0.0, day.hours[20].total)
        assertEquals(2.0, day.total, 1e-9)
        assertEquals(-3.0, day.hours[0].outdoorTemp)
        assertNull(day.hours[20].outdoorTemp)

        val s = c.parseStatus(HeatPump("HP1", "LWP"), Json.parseToJsonElement(STATUS_JSON).jsonObject)
        assertEquals(Activity.HOT_WATER, s.activity)
        assertEquals(21, s.flowTemperature)
        assertEquals(Activity.DEFROST, s.copy(defrosting = true).activity)
        assertEquals(Activity.HEATING, s.copy(direction = Direction.PUMP).activity)
    }

    @Test
    fun `parses month and year consumption`() {
        val c = client()
        val month = c.parsePeriod("2026-12", Json.parseToJsonElement(
            """{"historyDataList":[
              {"dataTime":"20261201","heatConsumption":20.5,"coolConsumption":null,"tankConsumption":2.1,"outdoorTemp":1},
              {"dataTime":"20261202","heatConsumption":18,"coolConsumption":0,"tankConsumption":2},
              {"dataTime":"20261203","heatConsumption":-255,"coolConsumption":-255,"tankConsumption":-255}]}"""
        ).jsonObject, month = true)
        assertEquals(listOf(1, 2, 3), month.items.map { it.index })
        assertEquals(22.6, month.item(1)!!.total, 1e-9)
        assertEquals(1.0, month.item(1)!!.outdoorTemp)
        assertEquals(42.6, month.total, 1e-9)
        val year = c.parsePeriod("2026", Json.parseToJsonElement(
            """{"historyDataList":[{"dataTime":"202601","heatConsumption":600},{"dataTime":"202612","heatConsumption":300}]}"""
        ).jsonObject, month = false)
        assertEquals(listOf(1, 12), year.items.map { it.index })
        val vienna = java.time.ZoneId.of("Europe/Vienna")
        val jan1 = java.time.ZonedDateTime.of(2027, 1, 1, 3, 0, 0, 0, vienna).toInstant().toEpochMilli()
        assertTrue(month.copy(fetchedAt = jan1).isFinal(vienna))
        assertFalse(month.copy(fetchedAt = jan1 - 86_400_000L * 5).isFinal(vienna))
        assertTrue(year.copy(fetchedAt = jan1).isFinal(vienna))
    }

    @Test
    fun `tariff costs with tiers`() {
        val t = Tariff()
        assertEquals(3.075, t.cost(20.5), 1e-9)
        assertEquals(2.337, t.copy(mode = TariffMode.TIER2).cost(20.5), 1e-9)
        val auto = t.copy(mode = TariffMode.AUTO)
        // 10 kWh, davon 4 noch in Stufe 1 (3 496 kWh schon verbraucht)
        assertEquals((4 * 15.0 + 6 * 11.4) / 100, auto.cost(10.0, 3496.0), 1e-9)
        assertEquals(1.5, auto.cost(10.0, 0.0), 1e-9)
        assertEquals(11.4, auto.currentCt(4000.0))
        // Pauschale 64,80 € im Jahr: pro Tag 0,1775 €
        assertEquals(3.075 + 64.8 / 365, t.costWithFee(20.5, 1), 1e-9)
        assertEquals(64.8 / 365 * 7, t.costWithFee(0.0, 7), 1e-9)
        assertEquals(3.075, t.copy(includeBaseFee = false).costWithFee(20.5, 1), 1e-9)
    }

    @Test
    fun `heating analysis finds the heating limit`() {
        // 2 kWh mehr je 1 °C kälter, Heizgrenze 15 °C
        val stats = listOf(-5.0, 0.0, 5.0, 10.0).mapIndexed { i, t -> DailyStat("2026-12-0${i + 1}", 30 - 2 * t, 0.0, 2.0, t) }
        val a = HeatingAnalysis.of(stats)!!
        assertEquals(2.0, a.kwhPerDegree, 1e-9)
        assertEquals(15.0, a.heatingLimit!!, 1e-9)
        assertNull(HeatingAnalysis.of(stats.take(2)))
    }

    @Test
    fun `a day fetched before its end is not final and gets reloaded`() {
        val vienna = java.time.ZoneId.of("Europe/Vienna")
        fun at(y: Int, m: Int, d: Int, h: Int) =
            java.time.ZonedDateTime.of(y, m, d, h, 0, 0, 0, vienna).toInstant().toEpochMilli()
        val day = DayConsumption("2026-12-09", (0..23).map { HourConsumption(it) })
        // alter Cache ohne Abrufzeit
        assertEquals(false, day.isFinal(vienna))
        // am selben Tag um 16 Uhr geladen (Fall aus dem Screenshot: Balken nur bis 15 Uhr)
        assertEquals(false, day.copy(fetchedAt = at(2026, 12, 9, 16)).isFinal(vienna))
        // kurz nach Mitternacht: letzte Stunde evtl. noch nicht in der Cloud
        assertEquals(false, day.copy(fetchedAt = at(2026, 12, 10, 1)).isFinal(vienna))
        assertEquals(true, day.copy(fetchedAt = at(2026, 12, 10, 2)).isFinal(vienna))
        assertEquals(true, day.copy(fetchedAt = at(2026, 12, 10, 7)).isFinal(vienna))
    }

    @Test
    fun `operation cycles like the control panel and is sent as one command`() {
        val c = client()
        val s = c.parseStatus(HeatPump("HP1", "LWP"), Json.parseToJsonElement(STATUS_JSON).jsonObject)
        assertEquals(Operation.HEAT_AND_WATER, s.operation)
        assertFalse(s.coolingSupported) // Kühlwerte sind 126 = ungültig
        assertEquals(Operation.HEAT, Operation.HEAT_AND_WATER.next(false))
        assertEquals(Operation.WATER, Operation.HEAT.next(false))
        assertEquals(Operation.HEAT_AND_WATER, Operation.WATER.next(false))
        assertEquals(Operation.COOL, Operation.HEAT.next(true))
        assertEquals(Operation.COOL_AND_WATER, Operation.COOL.next(true))
        assertEquals(Operation.WATER, Operation.COOL_AND_WATER.next(true))

        c.setOperation(HeatPump("HP1", "LWP"), s, Operation.WATER)
        val body = Json.parseToJsonElement(requests.last { it.path == "/remote/v1/app/common/transfer" }.body.readUtf8()).jsonObject
        val param = body["bodyParam"]!!.jsonObject
        assertEquals("0", param["operationMode"].toString())
        assertEquals("1", param["operationStatus"].toString())
        assertEquals("[{\"zoneId\":1,\"operationStatus\":0,\"heatSet\":22}]", param["zoneStatus"].toString())
        assertEquals("{\"operationStatus\":1}", param["tankStatus"].toString())

        assertFalse(s.forceHotWater)
        c.setForceHotWater(HeatPump("HP1", "LWP"), true)
        val force = Json.parseToJsonElement(requests.last { it.path == "/remote/v1/app/common/transfer" }.body.readUtf8()).jsonObject["bodyParam"]!!.jsonObject
        assertEquals("1", force["forceDHW"].toString())

        c.setOperation(HeatPump("HP1", "LWP"), s, Operation.COOL)
        val cool = Json.parseToJsonElement(requests.last { it.path == "/remote/v1/app/common/transfer" }.body.readUtf8()).jsonObject["bodyParam"]!!.jsonObject
        assertEquals("3", cool["operationMode"].toString())
        assertEquals("{\"operationStatus\":0}", cool["tankStatus"].toString())
    }

    @Test
    fun `quiet, powerful, heater, holiday and defrost commands match aioaquarea`() {
        val c = client()
        val pump = HeatPump("HP1", "LWP")
        fun lastParam() = Json.parseToJsonElement(
            requests.last { it.path == "/remote/v1/app/common/transfer" }.body.readUtf8()
        ).jsonObject["bodyParam"]!!.jsonObject

        c.setQuietMode(pump, 2)
        assertEquals("2", lastParam()["quietMode"].toString())
        c.setPowerful(pump, PowerfulTime.MIN_60)
        assertEquals("2", lastParam()["powerfulRequest"].toString())
        c.setForceHeater(pump, true)
        assertEquals("1", lastParam()["forceHeater"].toString())
        c.setHolidayTimer(pump, false)
        assertEquals("0", lastParam()["holidayTimer"].toString())
        c.requestDefrost(pump)
        assertEquals("1", lastParam()["forcedefrost"].toString())

        val s = c.parseStatus(pump, Json.parseToJsonElement(
            """{"status":{"operationStatus":1,"operationMode":1,"quietMode":3,"powerful":1,"forceHeater":1,"holidayTimer":0}}"""
        ).jsonObject)
        assertEquals(3, s.quietMode)
        assertEquals(PowerfulTime.MIN_30, PowerfulTime.fromApi(s.powerful))
        assertTrue(s.forceHeater)
        assertFalse(s.holidayTimer)
    }

    @Test
    fun `api errors in the message field are raised`() {
        val c = client()
        val pump = HeatPump("HP1", "x")
        server.dispatcher.let { original ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) =
                    if (request.path == "/remote/v1/app/common/transfer")
                        MockResponse().setBody("""{"message":[{"errorCode":"1-0012","errorMessage":"Device offline"}]}""")
                    else original.dispatch(request)
            }
        }
        val e = runCatching { c.setTankTemperature(pump, 50) }.exceptionOrNull()
        assertTrue(e is ApiException && e.code == "1-0012", "got $e")
    }

    @Test
    fun `expired token is renewed once and a slow live query falls back to cached values`() {
        val c = client()
        val pump = HeatPump("HP1", "x")
        var tokenErrors = 0
        server.dispatcher.let { original ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path == "/remote/v1/app/common/transfer") {
                        val body = request.body.readUtf8()
                        requests += request
                        if (tokenErrors++ == 0) return MockResponse().setBody("""{"message":"Token expires"}""")
                        // Live-Abfrage hängt (Pumpe schläft), zwischengespeicherte Werte kommen sofort
                        if ("deviceDirect=1" in body) return MockResponse().setBody(STATUS_JSON)
                            .setBodyDelay(ComfortCloudClient.DIRECT_TIMEOUT_SEC + 3, java.util.concurrent.TimeUnit.SECONDS)
                        return MockResponse().setBody(STATUS_JSON)
                    }
                    return original.dispatch(request)
                }
            }
        }
        val started = System.currentTimeMillis()
        val s = c.status(pump)
        assertEquals(4, s.outdoorTemperature)
        assertTrue(System.currentTimeMillis() - started < (ComfortCloudClient.DIRECT_TIMEOUT_SEC + 3) * 1000)
        assertEquals(2, requests.count { it.path == "/oauth/token" }) // Login + Erneuerung
    }

    companion object {
        const val STATUS_JSON = """{"status":{"operationStatus":1,"operationMode":1,"direction":2,"deiceStatus":0,
            "outdoorNow":4,"faultStatus":[],
            "zoneStatus":[{"zoneId":1,"operationStatus":1,"temperatureNow":21,"heatSet":22,"heatMin":10,"heatMax":30,
                           "coolSet":126,"coolMin":126,"coolMax":126}],
            "tankStatus":{"operationStatus":1,"temperatureNow":48,"heatSet":50,"heatMin":40,"heatMax":65}}}"""
    }
}
