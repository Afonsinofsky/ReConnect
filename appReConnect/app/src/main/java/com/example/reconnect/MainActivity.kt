package com.example.reconnect

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.reconnect.ui.theme.ReConnectTheme
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

class MainActivity : ComponentActivity() {

    private lateinit var bleManager: BleNotifierManager
    private var notificationAccessEnabled by mutableStateOf(false)

    private val requestPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        // Assim que o utilizador responder ao diálogo, tentar iniciar o scan BLE
        bleManager.scanAndConnect()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        bleManager = BleHolder.getOrCreate(applicationContext)
        notificationAccessEnabled = isNotificationServiceEnabled()

        val requestedPermissions = checkAndRequestPermissions()

        // Só abre automaticamente as definições se não houver diálogo de permissões aberto
        if (!notificationAccessEnabled && !requestedPermissions) {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        setContent {
            ReConnectTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    MainScreen(
                        bleManager = bleManager,
                        notificationAccessEnabled = notificationAccessEnabled,
                        onOpenNotificationSettings = {
                            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        },
                        modifier = Modifier.padding(innerPadding),
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        notificationAccessEnabled = isNotificationServiceEnabled()
        bleManager.scanAndConnect()
    }

    private fun checkAndRequestPermissions(): Boolean {
        val permissionsList = mutableListOf(
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.RECEIVE_SMS,
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissionsList.add(Manifest.permission.BLUETOOTH_SCAN)
            permissionsList.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            permissionsList.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        val missingPermissions = permissionsList.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missingPermissions.isNotEmpty()) {
            requestPermissionsLauncher.launch(missingPermissions.toTypedArray())
            return true
        }
        return false
    }

    private fun isNotificationServiceEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        return (flat != null) && flat.contains(packageName)
    }
}

// Objeto global simples para permitir que o NotificationListenerService e Receivers acedam ao BLE
object BleHolder {
    @SuppressLint("StaticFieldLeak")
    @Volatile
    private var bleManager: BleNotifierManager? = null

    fun getOrCreate(context: Context): BleNotifierManager {
        return bleManager ?: synchronized(this) {
            bleManager ?: BleNotifierManager(context.applicationContext).also {
                bleManager = it
            }
        }
    }
}

@Composable
fun MainScreen(
    bleManager: BleNotifierManager,
    notificationAccessEnabled: Boolean,
    onOpenNotificationSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val connectionState by bleManager.connectionState.collectAsState()
    val connectedDeviceName by bleManager.connectedDeviceName.collectAsState()
    val lastSentSlot by bleManager.lastSentSlot.collectAsState()

    val phoneNumbers = remember {
        mutableStateListOf(*PhoneMapping.getAll(context).toTypedArray())
    }
    var deviceName by remember {
        mutableStateOf(PhoneMapping.getDeviceName(context))
    }
    var isFirstComposition by remember { mutableStateOf(true) }

    // Se o utilizador alterar o nome do ESP e não carregar em "Ligar", reinicia o scan após uma breve pausa
    LaunchedEffect(deviceName) {
        if (isFirstComposition) {
            isFirstComposition = false
            return@LaunchedEffect
        }
        delay(800.milliseconds)
        bleManager.restartScan()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
    ) {
        Text(
            text = "ReConnect",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(bottom = 4.dp),
        )

        val baseStatus = if (connectedDeviceName != null) {
            "${connectionState.label} ($connectedDeviceName)"
        } else {
            connectionState.label
        }
        val statusLine = if (lastSentSlot != null) {
            "$baseStatus  •  Último enviado: $lastSentSlot"
        } else {
            baseStatus
        }
        Text(
            text = statusLine,
            style = MaterialTheme.typography.bodySmall,
            color = if (connectionState == BleConnectionState.CONNECTED) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.error
            },
            modifier = Modifier.padding(bottom = 8.dp),
        )

        if (!notificationAccessEnabled) {
            Button(
                onClick = onOpenNotificationSettings,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
            ) {
                Text("Ativar acesso às notificações")
            }
        }

        // Campo para escolher o nome BLE do dispositivo ESP a emparelhar
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
        ) {
            OutlinedTextField(
                value = deviceName,
                onValueChange = { newName ->
                    deviceName = newName
                    PhoneMapping.setDeviceName(context, newName)
                },
                label = { Text("Nome do dispositivo ESP") },
                placeholder = { Text(PhoneMapping.DEFAULT_DEVICE_NAME) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = {
                        focusManager.clearFocus()
                        bleManager.restartScan()
                    },
                ),
                modifier = Modifier.weight(1f),
            )

            Button(
                onClick = {
                    focusManager.clearFocus()
                    bleManager.restartScan()
                },
            ) {
                Text("Ligar")
            }
        }

        Text(
            text = "Associe números de telefone aos slots 0-9",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 12.dp),
        )

        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(phoneNumbers) { index, phone ->
                PhoneSlotRow(
                    slot = index,
                    phone = phone,
                    onPhoneChanged = { newPhone ->
                        phoneNumbers[index] = newPhone
                        PhoneMapping.setPhone(context, index, newPhone)
                    },
                    onDone = { focusManager.clearFocus() },
                )
            }
        }
    }
}

@Composable
fun PhoneSlotRow(
    slot: Int,
    phone: String,
    onPhoneChanged: (String) -> Unit,
    modifier: Modifier = Modifier,
    onDone: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth(),
    ) {
        Text(
            text = slot.toString(),
            fontSize = 28.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.width(40.dp),
        )

        OutlinedTextField(
            value = phone,
            onValueChange = onPhoneChanged,
            label = { Text("Nº telefone") },
            placeholder = { Text("+351 912 345 678") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Phone,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            modifier = Modifier.weight(1f),
        )
    }
}
