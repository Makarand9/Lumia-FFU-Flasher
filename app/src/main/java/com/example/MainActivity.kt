package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.core.content.ContextCompat
import com.example.ui.FlasherViewModel
import com.example.ui.MainScreen
import com.example.ui.theme.MyApplicationTheme

class MainActivity : ComponentActivity() {

    private val viewModel: FlasherViewModel by viewModels()

    private fun handleUsbIntent(intent: Intent?) {
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            viewModel.onUsbDeviceAttached(device)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUsbIntent(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleUsbIntent(intent)

        setContent {
            MyApplicationTheme {
                // Request notification permission on Android 13+ so ForegroundService progress bar is visible
                val notifPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { /* User response handled gracefully */ }

                LaunchedEffect(Unit) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val granted = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!granted) {
                            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }

                // Storage Access Framework (SAF) picker for .ffu firmware files
                val ffuDocumentLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        viewModel.onFfuFilePicked(uri)
                    }
                }

                // SAF pickers for Qualcomm 9008 Emergency mode (no hard-coded phone models)
                val emergencyLoaderFilesLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenMultipleDocuments()
                ) { uris ->
                    if (uris.isNotEmpty()) {
                        viewModel.emergencyHolder.onLoaderFilesPicked(uris)
                    }
                }
                val emergencyLoaderFolderLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocumentTree()
                ) { treeUri ->
                    if (treeUri != null) {
                        viewModel.emergencyHolder.onLoaderFolderPicked(treeUri)
                    }
                }
                val emergencyGptLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        viewModel.emergencyHolder.onGptFilePicked(uri)
                    }
                }
                val emergencyFfuLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        viewModel.emergencyHolder.onEmergencyFfuPicked(uri)
                    }
                }
                val emergencyProgrammerLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        viewModel.emergencyHolder.onProgrammerPicked(uri)
                    }
                }
                val emergencyPayloadLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        viewModel.emergencyHolder.onPayloadPicked(uri)
                    }
                }

                MainScreen(
                    viewModel = viewModel,
                    onPickFfuFile = {
                        ffuDocumentLauncher.launch(arrayOf("*/*"))
                    },
                    onPickEmergencyLoaderFiles = {
                        emergencyLoaderFilesLauncher.launch(arrayOf("*/*"))
                    },
                    onPickEmergencyLoaderFolder = {
                        emergencyLoaderFolderLauncher.launch(null)
                    },
                    onPickEmergencyGptFile = {
                        emergencyGptLauncher.launch(arrayOf("*/*"))
                    },
                    onPickEmergencyFfuFile = {
                        emergencyFfuLauncher.launch(arrayOf("*/*"))
                    },
                    onPickEmergencyProgrammerFile = {
                        emergencyProgrammerLauncher.launch(arrayOf("*/*"))
                    },
                    onPickEmergencyPayloadFile = {
                        emergencyPayloadLauncher.launch(arrayOf("*/*"))
                    },
                    onShareLogFile = {
                        val shareIntent = viewModel.createShareLogIntent()
                        if (shareIntent != null) {
                            startActivity(shareIntent)
                        } else {
                            Toast.makeText(
                                this@MainActivity,
                                "Log file is not available yet.",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                )
            }
        }
    }
}
