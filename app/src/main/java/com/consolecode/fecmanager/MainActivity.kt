package com.consolecode.fecmanager

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { FecApp() } }
    }
}

class FecViewModel(private val dao: FecDao, private val bt: BluetoothSpp, private val adapter: BluetoothAdapter?) : ViewModel() {
    val cards = dao.observeCards().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val transactions = dao.observeTransactions().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val totalBalance = dao.observeTotalBalance().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)
    private val _status = MutableStateFlow("Bluetooth disconnected")
    val status = _status.asStateFlow()
    private val _devices = MutableStateFlow<List<BluetoothDevice>>(emptyList())
    val devices = _devices.asStateFlow()
    private val _message = MutableStateFlow("")
    val message = _message.asStateFlow()
    private val _gameCost = MutableStateFlow("10")
    val gameCost = _gameCost.asStateFlow()
    private val _registerNext = MutableStateFlow(false)
    val registerNext = _registerNext.asStateFlow()

    init { viewModelScope.launch { _gameCost.value = dao.getSetting("game_cost") ?: "10" } }

    fun setMessage(s: String) { _message.value = s }
    fun setRegisterNext(v: Boolean) { _registerNext.value = v }
    fun refreshDevices() { viewModelScope.launch {
        try { _devices.value = bt.pairedDevices() } catch (e: Exception) { _message.value = e.message ?: "Cannot list paired devices" }
    } }

    fun connect(device: BluetoothDevice) { viewModelScope.launch {
        try {
            bt.connect(device, onLine = { line -> viewModelScope.launch { handleLine(line) } },
                onState = { state -> _status.value = state })
        } catch (e: Exception) { _status.value = "Connection failed: ${e.message}" }
    } }

    fun disconnect() { viewModelScope.launch { bt.disconnect(); _status.value = "Bluetooth disconnected" } }

    private suspend fun handleLine(line: String) {
        _message.value = "Received: $line"
        val p = line.split(',')
        if (p.size != 3 || p[0].trim() != "TAP") return
        val requestId = p[1].trim()
        val uid = p[2].trim().replace(":", "").replace(" ", "").uppercase(Locale.US)
        if (!uid.matches(Regex("[0-9A-F]{4,20}"))) {
            bt.send("DECLINED,$requestId,INVALID_UID"); return
        }
        if (_registerNext.value) {
            _registerNext.value = false
            val existing = dao.getCard(uid)
            if (existing == null && dao.cardCount() >= 20) {
                bt.send("DECLINED,$requestId,CARD_LIMIT")
                _message.value = "Card limit reached (20)."
                return
            }
            if (existing == null) dao.insertCard(CardEntity(uid = uid, label = "Card ${uid.takeLast(4)}"))
            val card = dao.getCard(uid)!!
            bt.send("DECLINED,$requestId,REGISTERED")
            _message.value = "Registered $uid. Current balance: ${card.balance}"
            return
        }
        try {
            val cost = (_gameCost.value.toLongOrNull() ?: 10L).coerceAtLeast(0L)
            val balance = dao.debitForGame(uid, cost)
            bt.send("APPROVED,$requestId,$balance")
            _message.value = "APPROVED: $uid | Remaining balance: $balance"
        } catch (e: Exception) {
            val reason = e.message ?: "DECLINED"
            val protocolReason = when (reason) {
                "UNKNOWN_CARD" -> "UNKNOWN_CARD"
                "INACTIVE_CARD" -> "INACTIVE_CARD"
                "LOW_BALANCE" -> "LOW_BALANCE"
                else -> "DECLINED"
            }
            bt.send("DECLINED,$requestId,$protocolReason")
            _message.value = "DECLINED: $uid | $protocolReason"
        }
    }

    fun addCard(uidRaw: String, label: String) { viewModelScope.launch {
        val uid = uidRaw.trim().replace(":", "").replace(" ", "").uppercase(Locale.US)
        try {
            require(uid.matches(Regex("[0-9A-F]{4,20}"))) { "Enter a valid hexadecimal UID." }
            require(dao.getCard(uid) == null) { "Card already exists." }
            require(dao.cardCount() < 20) { "Maximum 20 cards reached." }
            dao.insertCard(CardEntity(uid, label.trim().ifBlank { "Card ${uid.takeLast(4)}" }))
            _message.value = "Card $uid added."
        } catch (e: Exception) { _message.value = e.message ?: "Unable to add card." }
    } }

    fun recharge(uid: String, amountText: String) { viewModelScope.launch {
        try {
            val amount = amountText.toLongOrNull() ?: error("Enter a valid whole-number amount.")
            dao.recharge(uid, amount, "Manual recharge")
            _message.value = "Recharge successful: $uid +$amount"
        } catch (e: Exception) { _message.value = e.message ?: "Recharge failed." }
    } }

    fun toggleCard(card: CardEntity) { viewModelScope.launch { dao.updateCard(card.copy(active = !card.active)) } }
    fun deleteCard(card: CardEntity) { viewModelScope.launch { dao.deleteCard(card.uid); _message.value = "Deleted ${card.uid}" } }
    fun saveCost(value: String) { viewModelScope.launch {
        val cost = value.toLongOrNull()
        if (cost == null || cost < 0) { _message.value = "Game cost must be a non-negative whole number."; return@launch }
        dao.putSetting(SettingEntity("game_cost", cost.toString()))
        _gameCost.value = cost.toString()
        _message.value = "Game cost saved: $cost"
    } }

    override fun onCleared() { super.onCleared(); viewModelScope.launch { bt.disconnect() } }
}

@Suppress("UNCHECKED_CAST")
class FecVmFactory(private val dao: FecDao, private val bt: BluetoothSpp, private val adapter: BluetoothAdapter?) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T = FecViewModel(dao, bt, adapter) as T
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FecApp() {
    val context = LocalContext.current
    val manager = remember { context.getSystemService(BluetoothManager::class.java) }
    val adapter = remember { manager?.adapter }
    val database = remember { FecDatabase.get(context) }
    val bt = remember { BluetoothSpp(adapter) }
    val vm: FecViewModel = viewModel(factory = FecVmFactory(database.dao(), bt, adapter))
    val cards by vm.cards.collectAsState()
    val transactions by vm.transactions.collectAsState()
    val total by vm.totalBalance.collectAsState()
    val status by vm.status.collectAsState()
    val devices by vm.devices.collectAsState()
    val message by vm.message.collectAsState()
    val cost by vm.gameCost.collectAsState()
    val registerNext by vm.registerNext.collectAsState()
    var tab by remember { mutableStateOf("Dashboard") }
    var uid by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var rechargeAmount by remember { mutableStateOf("") }
    var selectedUid by remember { mutableStateOf("") }
    var costInput by remember(cost) { mutableStateOf(cost) }

    val permission = if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_CONNECT else Manifest.permission.BLUETOOTH
    var hasPermission by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasPermission = granted
        if (granted) vm.refreshDevices()
    }

    Scaffold(topBar = {
        TopAppBar(title = { Text("FEC Card Manager", fontWeight = FontWeight.Bold) },
            actions = { IconButton(onClick = { if (hasPermission) vm.refreshDevices() else permissionLauncher.launch(permission) }) { Icon(Icons.Default.Refresh, "Refresh paired devices") } })
    }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                Column(Modifier.padding(12.dp)) {
                    Text(status, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { if (hasPermission) vm.refreshDevices() else permissionLauncher.launch(permission) }) { Icon(Icons.Default.Bluetooth, null); Spacer(Modifier.width(6.dp)); Text("Find paired HC-05") }
                        OutlinedButton(onClick = { vm.disconnect() }) { Text("Disconnect") }
                    }
                    devices.forEach { device ->
                        TextButton(onClick = { if (hasPermission) vm.connect(device) else permissionLauncher.launch(permission) }) {
                            Text("${device.name ?: "Bluetooth device"}  •  ${device.address}")
                        }
                    }
                }
            }
            NavigationBar {
                listOf("Dashboard", "Cards", "Transactions", "Settings").forEach { item ->
                    NavigationBarItem(selected = tab == item, onClick = { tab = item }, icon = { Text(item.take(1)) }, label = { Text(item) })
                }
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (tab) {
                    "Dashboard" -> {
                        Text("Dashboard", style = MaterialTheme.typography.headlineSmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            StatCard("Registered cards", "${cards.size}/20", Modifier.weight(1f))
                            StatCard("Total balance", total.toString(), Modifier.weight(1f))
                        }
                        StatCard("Game cost", cost, Modifier.fillMaxWidth())
                        Text("Latest activity", fontWeight = FontWeight.Bold)
                        Text(message.ifBlank { "Waiting for RFID tap…" })
                        transactions.take(5).forEach { Text("${it.type} • ${it.uid} • ${it.amount} • balance ${it.balanceAfter}") }
                    }
                    "Cards" -> {
                        Text("Card management", style = MaterialTheme.typography.headlineSmall)
                        OutlinedTextField(uid, { uid = it }, label = { Text("RFID UID (e.g. 8E097900)") }, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(label, { label = it }, label = { Text("Cardholder / label (optional)") }, modifier = Modifier.fillMaxWidth())
                        Button(onClick = { vm.addCard(uid, label); uid = ""; label = "" }) { Text("Add card") }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { vm.setRegisterNext(true); vm.setMessage("Tap a new card on the reader to register it.") }) { Text(if (registerNext) "Waiting for card…" else "Register next tap") }
                            if (registerNext) TextButton(onClick = { vm.setRegisterNext(false) }) { Text("Cancel") }
                        }
                        cards.forEach { card ->
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(card.label.ifBlank { card.uid }, fontWeight = FontWeight.Bold)
                                    Text("UID: ${card.uid}  •  Balance: ${card.balance}  •  ${if (card.active) "Active" else "Inactive"}")
                                    Row {
                                        TextButton(onClick = { selectedUid = card.uid }) { Text("Recharge") }
                                        TextButton(onClick = { vm.toggleCard(card) }) { Text(if (card.active) "Deactivate" else "Activate") }
                                        TextButton(onClick = { vm.deleteCard(card) }) { Text("Delete") }
                                    }
                                }
                            }
                        }
                        if (selectedUid.isNotBlank()) {
                            Text("Recharge ${selectedUid}")
                            OutlinedTextField(rechargeAmount, { rechargeAmount = it }, label = { Text("Amount (whole number)") })
                            Row {
                                Button(onClick = { vm.recharge(selectedUid, rechargeAmount); rechargeAmount = ""; selectedUid = "" }) { Text("Confirm recharge") }
                                TextButton(onClick = { selectedUid = "" }) { Text("Cancel") }
                            }
                        }
                    }
                    "Transactions" -> {
                        Text("Transactions", style = MaterialTheme.typography.headlineSmall)
                        transactions.forEach { tx ->
                            ListItem(headlineContent = { Text("${tx.type} • ${tx.uid}") },
                                supportingContent = { Text("${tx.note} • balance ${tx.balanceAfter} • ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(tx.createdAt))}") },
                                trailingContent = { Text(tx.amount.toString()) })
                            HorizontalDivider()
                        }
                    }
                    "Settings" -> {
                        Text("Settings", style = MaterialTheme.typography.headlineSmall)
                        OutlinedTextField(costInput, { costInput = it }, label = { Text("Game cost") })
                        Button(onClick = { vm.saveCost(costInput) }) { Text("Save game cost") }
                        Text("Maximum cards: 20")
                        Text("Protocol: TAP,requestId,UID")
                        Text("Responses: APPROVED,requestId,balance or DECLINED,requestId,reason")
                        Text("Database: local SQLite on this phone")
                    }
                }
                if (message.isNotBlank()) {
                    HorizontalDivider()
                    Text(message, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@Composable
fun StatCard(title: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier) { Column(Modifier.padding(14.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
    } }
}
