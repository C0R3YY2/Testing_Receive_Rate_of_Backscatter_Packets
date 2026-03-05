import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class MainActivity : ComponentActivity() {

    private var bleScanner: BluetoothLeScanner? = null
    private val TI_COMPANY_ID = 0x000D // Texas Instruments Manufacturer ID

    // ========================================================================
    // HOT METRICS (Updated relentlessly by the background BLE Scanner thread)
    // We use Atomics because the BLE callback fires on a separate background thread.
    // ========================================================================
    private val bgCurrentCounter = AtomicInteger(-1)
    private val bgLastCounter = AtomicInteger(-1)
    private val bgTotalReceived = AtomicLong(0)
    private val bgTotalMissed = AtomicLong(0)
    private val bgStartTime = AtomicLong(0)

    // Jetpack Compose reactive state to start/stop the loop
    private var isScanningState = mutableStateOf(false)

    // BLE Scan Callback
    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord ?: return

            // The Android API automatically strips the AD headers, leaving only our payload
            val mfgData = record.getManufacturerSpecificData(TI_COMPANY_ID) ?: return

            if (mfgData.size >= 2) {
                // Reconstruct the 16-bit counter from the Little Endian bytes
                val counter = (mfgData[0].toInt() and 0xFF) or ((mfgData[1].toInt() and 0xFF) shl 8)

                bgTotalReceived.incrementAndGet()

                val last = bgLastCounter.get()
                if (last != -1) {
                    var diff = counter - last

                    // Handle the wrap-around logic (1000 back to 1)
                    if (diff < 0) diff += 1000

                    // If difference is > 1, the phone hopped channels and we missed packets
                    // We bound it to 800 to ignore bizarre out-of-order OS delivery anomalies
                    if (diff in 2..800) {
                        bgTotalMissed.addAndGet((diff - 1).toLong())
                    }
                }
                bgLastCounter.set(counter)
                bgCurrentCounter.set(counter)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            super.onScanFailed(errorCode)
            runOnUiThread {
                Toast.makeText(this@MainActivity, "Scan failed: $errorCode", Toast.LENGTH_SHORT).show()
                isScanningState.value = false
            }
        }
    }

    // Android Permission Launcher
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.entries.all { it.value }
        if (allGranted) {
            startBleScan()
        } else {
            Toast.makeText(this, "Permissions denied", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bleScanner = bluetoothManager.adapter?.bluetoothLeScanner

        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    BackscatterDashboard()
                }
            }
        }
    }

    private fun checkPermissionsAndStart() {
        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        val missing = required.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            startBleScan()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleScan() {
        if (bleScanner == null) {
            Toast.makeText(this, "Bluetooth not supported/enabled", Toast.LENGTH_SHORT).show()
            return
        }

        // HARDWARE FILTER: We filter exclusively for the Texas Instruments Company ID.
        // This offloads the packet rejection entirely to the Bluetooth Controller hardware chip.
        val filter = ScanFilter.Builder()
            .setManufacturerData(TI_COMPANY_ID, byteArrayOf())
            .build()

        // AGGRESSIVE SETTINGS: 100% Duty Cycle, No Deduplication
        val settingsBuilder = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setReportDelay(0)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            settingsBuilder.setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            settingsBuilder.setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
        }

        // Reset metrics
        bgLastCounter.set(-1)
        bgCurrentCounter.set(-1)
        bgTotalReceived.set(0)
        bgTotalMissed.set(0)
        bgStartTime.set(System.currentTimeMillis())

        try {
            bleScanner?.startScan(listOf(filter), settingsBuilder.build(), scanCallback)
            isScanningState.value = true
        } catch (e: Exception) {
            Toast.makeText(this, "Error starting scan", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan() {
        if (isScanningState.value) {
            bleScanner?.stopScan(scanCallback)
            isScanningState.value = false
        }
    }

    @Composable
    fun BackscatterDashboard() {
        // UI State Variables
        var uiCounter by remember { mutableIntStateOf(-1) }
        var uiReceived by remember { mutableLongStateOf(0L) }
        var uiMissed by remember { mutableLongStateOf(0L) }
        var uiThroughput by remember { mutableDoubleStateOf(0.0) }
        var uiSuccessRate by remember { mutableDoubleStateOf(0.0) }

        // DECOUPLED UI UPDATER:
        // This safely bridges the high-speed background data to the UI 4 times a second.
        LaunchedEffect(isScanningState.value) {
            while (isScanningState.value) {
                uiCounter = bgCurrentCounter.get()
                uiReceived = bgTotalReceived.get()
                uiMissed = bgTotalMissed.get()

                val elapsedSecs = (System.currentTimeMillis() - bgStartTime.get()) / 1000.0
                uiThroughput = if (elapsedSecs > 0) uiReceived / elapsedSecs else 0.0

                val totalTransmitted = uiReceived + uiMissed
                uiSuccessRate = if (totalTransmitted > 0) (uiReceived.toDouble() / totalTransmitted) * 100.0 else 0.0

                delay(250)
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = if (isScanningState.value) "Status: Scanning (CH 37/38/39)" else "Status: Idle",
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = if (isScanningState.value) Color(0xFF2E7D32) else Color.Gray
            )

            Spacer(modifier = Modifier.height(32.dp))

            Text(
                text = "Counter: ${if (uiCounter == -1) "--" else uiCounter}",
                fontSize = 54.sp,
                fontWeight = FontWeight.Black,
                color = MaterialTheme.colorScheme.primary
            )

            Spacer(modifier = Modifier.height(32.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFEEEEEE)),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    MetricRow("Received:", "$uiReceived")
                    MetricRow("Missed (CH Hop):", "$uiMissed")
                    MetricRow("Success Rate:", String.format("%.1f %%", uiSuccessRate))
                    MetricRow("Throughput:", String.format("%.1f pkts/sec", uiThroughput))
                }
            }

            Spacer(modifier = Modifier.height(48.dp))

            Button(
                onClick = { if (isScanningState.value) stopBleScan() else checkPermissionsAndStart() },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(60.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isScanningState.value) Color(0xFFD32F2F) else MaterialTheme.colorScheme.primary
                )
            ) {
                Text(
                    text = if (isScanningState.value) "STOP SCANNING" else "START SCANNING",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }

    @Composable
    fun MetricRow(label: String, value: String) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = label, fontSize = 16.sp, color = Color.DarkGray)
            Text(text = value, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.Black)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopBleScan()
    }
}