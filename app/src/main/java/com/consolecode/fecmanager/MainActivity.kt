
package com.consolecode.fecmanager

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch

// =====================================================
// VIEW MODEL
// =====================================================

class FecViewModel(
    private val dao: FecDao,
    private val bluetooth: BluetoothSpp
) : ViewModel() {

    val cards = dao.cards()
    val transactions = dao.transactions()
    val totalBalance = dao.totalBalance()

    var connected by mutableStateOf(false)
        private set

    var status by mutableStateOf("Bluetooth disconnected")
        private set

    var gameCost by mutableLongStateOf(10L)
        private set

    private var tapListenerRunning = false

    init {
        viewModelScope.launch {
            gameCost = dao.getSetting("game_cost")?.toLongOrNull() ?: 10L
            dao.setSetting(SettingEntity("game_cost", gameCost.toString()))
        }
    }

    // ---------------- BLUETOOTH CONNECT ----------------

    fun connect(device: BluetoothDevice) {

        if (connected) {
            status = "Already connected"
            return
        }

        viewModelScope.launch {

            try {
                status = "Connecting to HC-05..."

                bluetooth.connect(device)

                connected = true
                status = "HC-05 connected"

                startListening()

            } catch (e: Exception) {

                connected = false
                status = "Connection failed: ${e.message}"
            }
        }
    }

    // ---------------- LISTEN TO ARDUINO ----------------

    private fun startListening() {

        if (tapListenerRunning) return

        tapListenerRunning = true

        viewModelScope.launch {
            var terminalStatus: String? = null

            try {

                while (bluetooth.isConnected()) {

                    val message = bluetooth.readLine()

                    if (message != null) {
                        handleArduinoMessage(message.trim())
                    }
                }

            } catch (e: Exception) {

                terminalStatus = "Tap processing failed: ${e.message ?: "unknown error"}"

            } finally {

                tapListenerRunning = false
                connected = false
                status = terminalStatus ?: "Bluetooth disconnected"
            }
        }
    }

    // ---------------- HANDLE RFID TAP ----------------

    private suspend fun handleArduinoMessage(message: String) {

        val parts = message.split(",").map { it.trim() }

        if (parts.firstOrNull() != "TAP") {
            status = "Unrecognized Arduino message: $message"
            return
        }

        if (parts.size != 3 || parts[1].isBlank() || parts[2].isBlank()) {
            status = "Invalid TAP message. Expected TAP,<requestId>,<UID>"
            return
        }

        val requestId = parts[1]
        val uid = parts[2].replace(" ", "").uppercase()
        status = "Card tapped: $uid"

        val card = dao.getCard(uid)
        val cost = gameCost

        if (card == null) {

            bluetooth.send(
                "DECLINED,$requestId,UNKNOWN_CARD"
            )

            status = "Unknown card: $uid"
            return
        }

        if (!card.active) {

            bluetooth.send(
                "DECLINED,$requestId,INACTIVE"
            )

            status = "Card inactive"
            return
        }

        if (card.balance < cost) {

            bluetooth.send(
                "DECLINED,$requestId,LOW_BALANCE"
            )

            status = "Insufficient balance"
            return
        }

        // Atomic Room transaction.
        val approved = dao.debitGame(uid, cost)

        if (!approved) {

            bluetooth.send(
                "DECLINED,$requestId,DECLINED"
            )

            return
        }

        val updatedCard = dao.getCard(uid)
        val balance = updatedCard?.balance ?: 0L

        bluetooth.send(
            "APPROVED,$requestId,$balance"
        )

        status = "GAME APPROVED: $uid"
    }

    // ---------------- ADD CARD ----------------

    fun addCard(
        uid: String,
        name: String,
        balance: Long
    ) {

        viewModelScope.launch {

            val normalized = uid
                .replace(" ", "")
                .uppercase()

            if (normalized.isBlank()) {
                status = "Enter card UID"
                return@launch
            }

            if (balance < 0) {
                status = "Invalid balance"
                return@launch
            }

            if (dao.getCard(normalized) == null &&
                dao.cardCount() >= 20
            ) {

                status = "Maximum 20 cards reached"
                return@launch
            }

            dao.saveCard(
                CardEntity(
                    uid = normalized,
                    label = name,
                    balance = balance,
                    active = true
                )
            )

            status = "Card registered: $normalized"
        }
    }

    // ---------------- RECHARGE ----------------

    fun recharge(uid: String, amount: Long) {

        viewModelScope.launch {

            if (amount <= 0) {
                status = "Enter valid recharge amount"
                return@launch
            }

            val normalized = uid
                .replace(" ", "")
                .uppercase()

            if (dao.recharge(normalized, amount)) {
                status = "Recharge successful"
            } else {
                status = "Recharge failed"
            }
        }
    }

    // ---------------- ACTIVATE / DEACTIVATE ----------------

    fun toggleCard(card: CardEntity) {

        viewModelScope.launch {

            dao.saveCard(
                card.copy(active = !card.active)
            )

            status = if (card.active) {
                "Card deactivated"
            } else {
                "Card activated"
            }
        }
    }

    // ---------------- DELETE CARD ----------------

    fun deleteCard(card: CardEntity) {

        viewModelScope.launch {

            dao.deleteCard(card.uid)

            status = "Card deleted"
        }
    }

    // ---------------- GAME COST ----------------

    fun updateGameCost(value: Long) {

        if (value < 0) {
            status = "Invalid game cost"
            return
        }

        viewModelScope.launch {

            dao.setSetting(
                SettingEntity("game_cost", value.toString())
            )

            gameCost = value

            status = "Game cost updated"
        }
    }

    // ---------------- DISCONNECT ----------------

    fun disconnect() {

        viewModelScope.launch {

            bluetooth.disconnect()

            connected = false
            tapListenerRunning = false

            status = "Bluetooth disconnected"
        }
    }
}

// =====================================================
// MAIN ACTIVITY
// =====================================================

class MainActivity : ComponentActivity() {

    private lateinit var viewModel: FecViewModel

    private var permissionGranted by mutableStateOf(false)

    private var bluetoothAdapter: BluetoothAdapter? = null

    private val bluetoothPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { permissions ->

            val granted = permissions.values.all { it }

            permissionGranted = granted

            if (!granted) {
                // User must grant both permissions for Android 12+.
            }
        }

    private fun requestBluetoothPermissions() {

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {

            val permissions = arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )

            val missing = permissions.filter {

                ContextCompat.checkSelfPermission(
                    this,
                    it
                ) != PackageManager.PERMISSION_GRANTED

            }

            if (missing.isNotEmpty()) {

                bluetoothPermissionLauncher.launch(
                    missing.toTypedArray()
                )

            } else {

                permissionGranted = true
            }

        } else {

            permissionGranted = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {

        super.onCreate(savedInstanceState)

        val manager = getSystemService(
            Context.BLUETOOTH_SERVICE
        ) as? BluetoothManager

        bluetoothAdapter = manager?.adapter

        val database = FecDatabase.get(this)

        viewModel = FecViewModel(
            database.dao(),
            BluetoothSpp(bluetoothAdapter)
        )

        requestBluetoothPermissions()

        setContent {

            MaterialTheme {

                FecDashboard(
                    viewModel = viewModel,
                    adapter = bluetoothAdapter,
                    permissionGranted = permissionGranted,
                    onDisconnect = {
                        viewModel.disconnect()
                    },
                    onRequestPermission = {
                        requestBluetoothPermissions()
                    }
                )
            }
        }
    }
}

// =====================================================
// DASHBOARD
// =====================================================

@SuppressLint("MissingPermission")
@Composable
fun FecDashboard(
    viewModel: FecViewModel,
    adapter: BluetoothAdapter?,
    permissionGranted: Boolean,
    onDisconnect: () -> Unit,
    onRequestPermission: () -> Unit
) {

    val cards by viewModel.cards.collectAsState(
        initial = emptyList()
    )

    val transactions by viewModel.transactions.collectAsState(
        initial = emptyList()
    )

    val total by viewModel.totalBalance.collectAsState(
        initial = 0L
    )

    var uid by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var initialBalance by remember { mutableStateOf("0") }

    var rechargeUid by remember { mutableStateOf("") }
    var rechargeAmount by remember { mutableStateOf("") }

    var costInput by remember(viewModel.gameCost) {
        mutableStateOf(viewModel.gameCost.toString())
    }

    val devices = remember(adapter, permissionGranted) {

        if (!permissionGranted || adapter == null) {
            emptyList()
        } else {

            try {
                adapter.bondedDevices?.toList() ?: emptyList()
            } catch (_: SecurityException) {
                emptyList()
            }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {

        // HEADER

        item {

            Text(
                "FEC CARD MANAGER",
                style = MaterialTheme.typography.headlineMedium
            )

            Text("Arduino UNO • RC522 • HC-05")
        }

        // DASHBOARD

        item {

            Card {

                Column(
                    Modifier.padding(16.dp)
                ) {

                    Text(
                        "Dashboard",
                        style = MaterialTheme.typography.titleLarge
                    )

                    Text("Registered cards: ${cards.size}/20")

                    Text("Total balance: $total")

                    Text("Game cost: ${viewModel.gameCost}")

                    Text("Status: ${viewModel.status}")
                }
            }
        }

        // BLUETOOTH

        item {

            Card {

                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {

                    Text(
                        "Bluetooth HC-05",
                        style = MaterialTheme.typography.titleLarge
                    )

                    if (!permissionGranted) {

                        Button(
                            onClick = onRequestPermission
                        ) {
                            Text("Grant Bluetooth permissions")
                        }

                    } else if (viewModel.connected) {

                        Text("Connected")

                        Button(
                            onClick = onDisconnect
                        ) {
                            Text("Disconnect")
                        }

                    } else {

                        Text("Paired devices")

                        if (devices.isEmpty()) {

                            Text("No paired devices. Pair HC-05 in Android settings.")

                        } else {

                            devices.forEach { device ->

                                Button(
                                    onClick = {
                                        viewModel.connect(device)
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {

                                    Text(
                                        "${device.name ?: "Bluetooth device"} - ${device.address}"
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // REGISTER CARD

        item {

            Card {

                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {

                    Text(
                        "Register card",
                        style = MaterialTheme.typography.titleLarge
                    )

                    OutlinedTextField(
                        value = uid,
                        onValueChange = { uid = it },
                        label = { Text("Card UID") },
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Customer name") },
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = initialBalance,
                        onValueChange = { initialBalance = it },
                        label = { Text("Initial balance") },
                        modifier = Modifier.fillMaxWidth()
                    )

                    Button(
                        onClick = {

                            viewModel.addCard(
                                uid,
                                name,
                                initialBalance.toLongOrNull() ?: 0L
                            )

                            uid = ""
                            name = ""
                            initialBalance = "0"
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Register card")
                    }
                }
            }
        }

        // RECHARGE

        item {

            Card {

                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {

                    Text(
                        "Recharge",
                        style = MaterialTheme.typography.titleLarge
                    )

                    OutlinedTextField(
                        value = rechargeUid,
                        onValueChange = { rechargeUid = it },
                        label = { Text("Card UID") },
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = rechargeAmount,
                        onValueChange = { rechargeAmount = it },
                        label = { Text("Amount") },
                        modifier = Modifier.fillMaxWidth()
                    )

                    Button(
                        onClick = {

                            viewModel.recharge(
                                rechargeUid,
                                rechargeAmount.toLongOrNull() ?: 0L
                            )

                            rechargeAmount = ""
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Recharge")
                    }
                }
            }
        }

        // GAME COST

        item {

            Card {

                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {

                    Text(
                        "Game settings",
                        style = MaterialTheme.typography.titleLarge
                    )

                    OutlinedTextField(
                        value = costInput,
                        onValueChange = { costInput = it },
                        label = { Text("Game cost") },
                        modifier = Modifier.fillMaxWidth()
                    )

                    Button(
                        onClick = {

                            val cost = costInput.toLongOrNull()

                            if (cost != null) {
                                viewModel.updateGameCost(cost)
                            }
                        }
                    ) {
                        Text("Save game cost")
                    }
                }
            }
        }

        // CARD LIST

        item {

            Text(
                "Registered cards",
                style = MaterialTheme.typography.titleLarge
            )
        }

        items(cards, key = { it.uid }) { card ->

            Card {

                Column(
                    Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {

                    Text(
                        card.label.ifBlank { "Unnamed card" },
                        style = MaterialTheme.typography.titleMedium
                    )

                    Text("UID: ${card.uid}")

                    Text("Balance: ${card.balance}")

                    Text(
                        if (card.active) "Active" else "Inactive"
                    )

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {

                        Button(
                            onClick = {
                                viewModel.toggleCard(card)
                            }
                        ) {
                            Text(
                                if (card.active) "Deactivate"
                                else "Activate"
                            )
                        }

                        OutlinedButton(
                            onClick = {
                                viewModel.deleteCard(card)
                            }
                        ) {
                            Text("Delete")
                        }
                    }
                }
            }
        }

        // TRANSACTIONS

        item {

            Text(
                "Transaction history",
                style = MaterialTheme.typography.titleLarge
            )
        }

        items(transactions, key = { it.id }) { transaction ->

            Card {

                Column(
                    Modifier.padding(12.dp)
                ) {

                    Text("${transaction.type}: ${transaction.amount}")

                    Text("UID: ${transaction.uid}")

                    Text("Balance after: ${transaction.balanceAfter}")

                    Text(
                        java.text.SimpleDateFormat(
                            "dd-MM-yyyy HH:mm:ss",
                            java.util.Locale.getDefault()
                        ).format(
                            java.util.Date(transaction.createdAt)
                        )
                    )
                }
            }
        }
    }
}
