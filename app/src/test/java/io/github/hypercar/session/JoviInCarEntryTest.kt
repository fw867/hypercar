package io.github.hypercar.session

import org.junit.Assert.assertEquals
import org.junit.Test

class JoviInCarEntryTest {
    @Test fun launchCarriesVivoMixingServiceAndAdbConnectType() {
        val extras = JoviInCarEntry.extras("7.0.0.9")
        assertEquals("com.vivo.car.networking", extras["bindPackageName"])
        assertEquals("com.vivo.vivo_car_service.CarLifeMixingService", extras["bindClassName"])
        assertEquals("7.0.0.9", extras["bindVersion"])
        assertEquals("vivo", extras["manufacturer"])
        assertEquals("com.baidu.carlife.service.CarlifeConnectService", JoviInCarEntry.SERVICE)
        assertEquals(12, JoviInCarEntry.USB_TYPE_ADB)
    }

    @Test fun shellArgumentsUseOnlySingleTokenValues() {
        val args = JoviInCarEntry.shellArguments("7.0.0.9")
        assertEquals(
            "--es bindPackageName com.vivo.car.networking " +
                "--es bindClassName com.vivo.vivo_car_service.CarLifeMixingService " +
                "--es bindVersion 7.0.0.9 --es manufacturer vivo --ei usb_type 12",
            args,
        )
        for (value in JoviInCarEntry.extras("7.0.0.9").values + JoviInCarEntry.DEFAULT_VERSION) {
            assertEquals("unsafe shell token: $value", false, value.any { it.isWhitespace() || it == ';' || it == '"' || it == '\'' })
        }
    }
}
