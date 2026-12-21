// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowContentResolver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
class TastaOtpTest {
    @Test fun findsCodes() {
        val cases = mapOf(
            "Your Google verification code is G-482913" to "482913",
            "G-482913 is your Google verification code." to "482913",
            "482913 is your Instagram code. Don't share it." to "482913",
            "Codul tau de verificare este 739201. Nu il comunica nimanui." to "739201",
            "Codul tău de verificare este 739201." to "739201",
            "BT: Cod de autorizare 849302 pentru tranzactia de 150,00 RON la EMAG.RO. Nu divulga codul." to "849302",
            "Suma 150 RON. Cod: 849302" to "849302",
            "WhatsApp code 123-456. Don't share this code with others" to "123456",
            "Your Uber code: 4821. Reply STOP" to "4821",
            "Use 553 912 to verify your Microsoft account" to "553912",
            "Revolut: 902114 is your login code, valid 10 min" to "902114",
            "Codul OTP pentru plata de 2.450,00 lei este 66120417" to "66120417",
            "Your code is K7Q2ZB" to "K7Q2ZB",
            "ING: parola unica 3058 2291 pentru autentificare" to "30582291",
        )
        for ((msg, code) in cases) assertEquals(code, TastaOtp.extract(msg), msg)
    }

    @Test fun ignoresOtherMessages() {
        for (msg in listOf(
            "Ne vedem la 19:30 in fata la mall",
            "Comanda 4829131 a fost livrata", // no code word
            "Factura de 249 RON scadenta pe 15.01.2027",
            "Call me at +40722123456",
            "Your code has been updated", // no number
            "Your PIN was changed on 12.03.2026", // a date
        )) assertNull(TastaOtp.extract(msg), msg)
    }

    class FakeSms(private val rows: List<Array<Any>>) : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor {
            val since = a!![0].toLong()
            return MatrixCursor(arrayOf("_id", "body", "date")).apply {
                rows.filter { (it[2] as Long) > since }.sortedByDescending { it[2] as Long }.forEach { addRow(it) }
            }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
    }

    @Test fun newestUnusedCodeFromInbox() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val now = System.currentTimeMillis()
        ShadowContentResolver.registerProviderInternal("sms", FakeSms(listOf(
            arrayOf(1L, "Your code is 111111", now - 20 * 60 * 1000L), // too old
            arrayOf(2L, "Codul de verificare: 222222", now - 60_000L),
            arrayOf(3L, "Ce faci diseara?", now - 30_000L),
        )))
        assertNull(TastaOtp.latest(app)) // no permission
        shadowOf(app).grantPermissions(Manifest.permission.READ_SMS)
        val code = TastaOtp.latest(app)!!
        assertEquals("222222", code.code)
        TastaOtp.markDone(code)
        assertNull(TastaOtp.latest(app))
    }
}
