package com.alskitchen.printer

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.starmicronics.stario10.InterfaceType
import com.starmicronics.stario10.StarConnectionSettings
import com.starmicronics.stario10.StarPrinter
import com.starmicronics.stario10.starxpandcommand.DocumentBuilder
import com.starmicronics.stario10.starxpandcommand.PrinterBuilder
import com.starmicronics.stario10.starxpandcommand.StarXpandCommandBuilder
import com.starmicronics.stario10.starxpandcommand.printer.CutType
import com.starmicronics.stario10.starxpandcommand.printer.ImageParameter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    companion object {
        // The only configuration baked into the app: the dashboard URL.
        const val DASHBOARD_URL = "https://als-kitchen-dashboard.vercel.app"
        const val RESTAURANT_NAME = "AL'S KITCHEN"

        // TSP100III prints 576 dots across on 80mm paper.
        // NOTE: the TSP100III series is graphics-only — it does not support
        // actionPrintText, so the receipt is rendered to a bitmap and sent
        // with actionPrintImage.
        private const val PRINT_WIDTH_PX = 576
        private const val RECEIPT_CHARS = 32

        private const val PREFS_NAME = "printer_prefs"
        private const val KEY_PRINTER_MAC = "printer_mac"
        private const val PERMISSION_REQUEST_CODE = 100
    }

    private lateinit var webView: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        requestBluetoothPermissions()

        webView = findViewById(R.id.webView)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(PrinterBridge(), "AndroidPrinter")

        // Long-press anywhere on the dashboard opens printer settings.
        webView.isLongClickable = true
        webView.setOnLongClickListener {
            showPrinterSettingsDialog()
            true
        }

        webView.loadUrl(DASHBOARD_URL)
    }

    @Deprecated("Deprecated in Android 13, still the simplest for this app")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    // ---------- Permissions ----------

    private fun requestBluetoothPermissions() {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), PERMISSION_REQUEST_CODE)
        }
    }

    // ---------- Printer settings (SharedPreferences) ----------

    private fun getSavedPrinterMac(): String =
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PRINTER_MAC, "") ?: ""

    private fun showPrinterSettingsDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            hint = "00:11:62:AA:BB:CC"
            setText(getSavedPrinterMac())
        }
        AlertDialog.Builder(this)
            .setTitle("Printer settings")
            .setMessage("Bluetooth MAC address of the Star TSP100III (shown in Android Bluetooth settings after pairing).")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val mac = input.text.toString().trim().uppercase(Locale.US)
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putString(KEY_PRINTER_MAC, mac).apply()
                toast(if (mac.isEmpty()) "Printer address cleared" else "Printer saved: $mac")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- JavaScript bridge ----------

    private var alarmJob: Job? = null

    inner class PrinterBridge {
        /**
         * Loud new-order alert. Called by the dashboard instead of its web
         * beep: WebView audio starts suspended until a user gesture and plays
         * at whatever the media volume happens to be, so a kitchen tablet
         * that nobody touches would stay silent. ToneGenerator at MAX_VOLUME
         * is not subject to any of that.
         */
        @JavascriptInterface
        fun beep() {
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val tone = ToneGenerator(AudioManager.STREAM_MUSIC, ToneGenerator.MAX_VOLUME)
                    repeat(3) {
                        tone.startTone(ToneGenerator.TONE_CDMA_ABBR_ALERT, 350)
                        delay(500)
                    }
                    tone.release()
                } catch (e: Exception) {
                    // no audio hardware / tone generator busy — ignore
                }
            }
        }

        /**
         * Rings continuously until stopAlarm() — the dashboard keeps it going
         * until every waiting order has been ACCEPTED. Idempotent: calling it
         * while already ringing does nothing.
         */
        @JavascriptInterface
        fun startAlarm() {
            if (alarmJob?.isActive == true) return
            alarmJob = lifecycleScope.launch(Dispatchers.IO) {
                val tone = try {
                    ToneGenerator(AudioManager.STREAM_MUSIC, ToneGenerator.MAX_VOLUME)
                } catch (e: Exception) {
                    return@launch
                }
                try {
                    while (isActive) {
                        tone.startTone(ToneGenerator.TONE_CDMA_ABBR_ALERT, 350)
                        delay(650)
                    }
                } finally {
                    tone.release()
                }
            }
        }

        @JavascriptInterface
        fun stopAlarm() {
            alarmJob?.cancel()
            alarmJob = null
        }

        @JavascriptInterface
        fun print(orderJson: String) {
            val mac = getSavedPrinterMac()
            if (mac.isEmpty()) {
                runOnUiThread {
                    toast("No printer configured — long-press the screen to set the printer address")
                }
                return
            }
            val lines = try {
                buildReceiptLines(orderJson)
            } catch (e: Exception) {
                runOnUiThread { toast("Bad order data: ${e.message}") }
                return
            }
            printReceipt(mac, lines)
        }
    }

    // ---------- Receipt formatting ----------

    private data class ReceiptItem(val qty: Int, val name: String)

    private fun buildReceiptLines(orderJson: String): List<String> {
        val order = JSONObject(orderJson)
        val name = order.optString("customer_name", "-")
        val phone = order.optString("customer_phone", "-")
        val total = order.optString("total_price", "")
        val items = extractItems(order)

        val sep = "-".repeat(RECEIPT_CHARS)
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())

        val lines = mutableListOf<String>()
        lines += sep
        lines += "Customer: $name"
        lines += "Phone:    $phone"
        lines += sep
        if (items.isNotEmpty()) {
            lines += padLine("ITEM", "QTY")
            lines += sep
            items.forEachIndexed { i, item ->
                val label = "${i + 1}. ${item.name}"
                // Wrap long item names; the qty goes on the item's last line.
                val wrapped = wrapText(label, RECEIPT_CHARS - 5)
                wrapped.forEachIndexed { j, row ->
                    lines += if (j == wrapped.size - 1) {
                        padLine(row, item.qty.toString())
                    } else {
                        row
                    }
                }
                lines += sep
            }
        }
        if (total.isNotEmpty()) {
            lines += padLine("TOTAL", "$$total")
            lines += sep
        }
        lines += timestamp
        lines += ""
        lines += center("Thank you!")
        return lines
    }

    /**
     * The dashboard sends a parsed `items` array of {qty, name}. Older pages
     * (or a reprint from a cached tab) only carry the raw free-form
     * `order_items` string from Retell/Zapier — parse it the same way the
     * dashboard does: split on commas/newlines, leading "2x"/"x2"/"2 " = qty.
     */
    private fun extractItems(order: JSONObject): List<ReceiptItem> {
        val parsed = order.optJSONArray("items")
        if (parsed != null && parsed.length() > 0) {
            return (0 until parsed.length()).mapNotNull { i ->
                val item = parsed.optJSONObject(i) ?: return@mapNotNull null
                ReceiptItem(item.optInt("qty", 1), item.optString("name", "?"))
            }
        }
        // Legacy payloads may carry order_items as an array of objects.
        val legacy = order.optJSONArray("order_items")
        if (legacy != null) {
            return (0 until legacy.length()).map { i ->
                val item = legacy.opt(i)
                if (item is JSONObject) {
                    ReceiptItem(
                        item.optInt("quantity", 1),
                        item.optString("name", item.optString("item_name", "?"))
                    )
                } else {
                    ReceiptItem(1, item.toString())
                }
            }
        }
        return parseItemsText(order.optString("order_items", ""))
    }

    private fun parseItemsText(text: String): List<ReceiptItem> {
        if (text.isBlank()) return emptyList()
        val xQty = Regex("^(\\d+)\\s*[xX]\\s+(.+)$")
        val qtyX = Regex("^[xX]\\s*(\\d+)\\s+(.+)$")
        val bareQty = Regex("^(\\d+)\\s+(.+)$")
        return text.split(',', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { part ->
                val m = xQty.find(part) ?: qtyX.find(part) ?: bareQty.find(part)
                if (m != null) {
                    ReceiptItem(m.groupValues[1].toInt(), m.groupValues[2].trim())
                } else {
                    ReceiptItem(1, part)
                }
            }
    }

    private fun wrapText(text: String, width: Int): List<String> {
        val lines = mutableListOf<String>()
        var current = StringBuilder()
        for (word in text.split(' ')) {
            when {
                current.isEmpty() -> current.append(word)
                current.length + 1 + word.length <= width -> current.append(' ').append(word)
                else -> {
                    lines += current.toString()
                    // Continuation lines are indented under the item number.
                    current = StringBuilder("   $word")
                }
            }
        }
        if (current.isNotEmpty()) lines += current.toString()
        return lines
    }

    private fun center(text: String): String {
        val pad = (RECEIPT_CHARS - text.length) / 2
        return if (pad > 0) " ".repeat(pad) + text else text
    }

    private fun padLine(left: String, right: String): String {
        if (right.isEmpty()) return left
        val space = RECEIPT_CHARS - left.length - right.length
        return if (space > 0) left + " ".repeat(space) + right else "$left $right"
    }

    /**
     * Renders the receipt to a bitmap: TSP100III is graphics-only, so text
     * commands are not supported and everything is drawn as an image.
     */
    private fun createReceiptBitmap(lines: List<String>): Bitmap {
        val titlePaint = Paint().apply {
            textSize = 44f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            color = Color.BLACK
            isAntiAlias = true
        }
        val bodyPaint = Paint().apply {
            textSize = 28f
            typeface = Typeface.MONOSPACE
            color = Color.BLACK
            isAntiAlias = true
        }
        val titleHeight = 60
        val lineHeight = 36
        val topMargin = 10
        val bottomMargin = 30
        val height = topMargin + titleHeight + lines.size * lineHeight + bottomMargin

        val bitmap = Bitmap.createBitmap(PRINT_WIDTH_PX, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)

        var y = topMargin + titleHeight - 14f
        val titleWidth = titlePaint.measureText(RESTAURANT_NAME)
        canvas.drawText(RESTAURANT_NAME, (PRINT_WIDTH_PX - titleWidth) / 2f, y, titlePaint)

        y = (topMargin + titleHeight + lineHeight - 8).toFloat()
        for (line in lines) {
            canvas.drawText(line, 0f, y, bodyPaint)
            y += lineHeight
        }
        return bitmap
    }

    // ---------- StarXpand printing ----------

    private fun printReceipt(mac: String, lines: List<String>) {
        val settings = StarConnectionSettings(InterfaceType.Bluetooth, mac)
        val printer = StarPrinter(settings, applicationContext)
        val bitmap = createReceiptBitmap(lines)

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val builder = StarXpandCommandBuilder()
                builder.addDocument(
                    DocumentBuilder().addPrinter(
                        PrinterBuilder()
                            .actionPrintImage(ImageParameter(bitmap, PRINT_WIDTH_PX))
                            .actionCut(CutType.Partial)
                    )
                )
                val commands = builder.getCommands()

                printer.openAsync().await()
                printer.printAsync(commands).await()
                runOnUiThread { toast("Receipt sent to printer") }
            } catch (e: Exception) {
                runOnUiThread { toast("Print failed: ${e.message}") }
            } finally {
                try {
                    printer.closeAsync().await()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
}
