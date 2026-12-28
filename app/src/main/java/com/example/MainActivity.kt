package com.example

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Usb
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.MenuBook
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.BootUsbViewModel
import com.example.ui.screens.GuideScreen
import com.example.ui.screens.ToolsScreen
import com.example.ui.screens.WriteScreen
import com.example.ui.theme.BootUsbTheme

private enum class AppDestination(
    val route: String,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    WRITE("write", R.string.nav_write, Icons.Rounded.Usb, Icons.Outlined.Usb),
    TOOLS("tools", R.string.nav_tools, Icons.Rounded.Build, Icons.Outlined.Build),
    GUIDE("guide", R.string.nav_guide, Icons.Rounded.MenuBook, Icons.Outlined.MenuBook)
}

class MainActivity : ComponentActivity() {

    private val viewModel: BootUsbViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()
        viewModel.handleAttachIntent(intent)

        setContent {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            BootUsbTheme(themeMode = uiState.themeMode) {
                BootUsbApp(viewModel = viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        viewModel.handleAttachIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshDevices(showToast = false)
    }
}

@Composable
private fun BootUsbApp(viewModel: BootUsbViewModel) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val usbDevices by viewModel.usbDevices.collectAsStateWithLifecycle()
    val storageVolumes by viewModel.storageVolumes.collectAsStateWithLifecycle()

    var currentDest by rememberSaveable { mutableStateOf(AppDestination.WRITE) }
    val snackbarHostState = remember { SnackbarHostState() }

    BackHandler(enabled = currentDest != AppDestination.WRITE) {
        currentDest = AppDestination.WRITE
    }

    LaunchedEffect(Unit) {
        viewModel.snackbarMessages.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!useRail) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 2.dp
                    ) {
                        AppDestination.entries.forEach { dest ->
                            val selected = currentDest == dest
                            val label = stringResource(dest.labelRes)
                            NavigationBarItem(
                                selected = selected,
                                onClick = { currentDest = dest },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = label
                                    )
                                },
                                label = { Text(label) },
                                modifier = Modifier.testTag("nav_${dest.route}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface,
                        modifier = Modifier
                            .fillMaxHeight()
                            .windowInsetsPadding(WindowInsets(0, 0, 0, 0))
                    ) {
                        Spacer(modifier = Modifier.weight(0.5f))
                        AppDestination.entries.forEach { dest ->
                            val selected = currentDest == dest
                            val label = stringResource(dest.labelRes)
                            NavigationRailItem(
                                selected = selected,
                                onClick = { currentDest = dest },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = label
                                    )
                                },
                                label = { Text(label) },
                                modifier = Modifier.testTag("nav_${dest.route}")
                            )
                        }
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    when (currentDest) {
                        AppDestination.WRITE -> WriteScreen(
                            uiState = uiState,
                            usbDevices = usbDevices,
                            onRefreshDevices = { viewModel.refreshDevices(showToast = true) },
                            onSelectUsbDevice = viewModel::selectUsbDevice,
                            onRequestUsbPermission = viewModel::requestUsbPermission,
                            onProbeUsbDevice = viewModel::probeUsbDevice,
                            onIsoPicked = viewModel::onIsoSelected,
                            onTargetFolderPicked = viewModel::onTargetFolderSelected,
                            onWriteModeChanged = viewModel::setWriteMode,
                            onOpenTools = { currentDest = AppDestination.TOOLS },
                            onStartClicked = viewModel::requestStartWriteConfirmation,
                            onConfirmStart = viewModel::startWriteOperation,
                            onDismissConfirm = viewModel::dismissConfirmWriteDialog,
                            onCancelActive = viewModel::cancelActiveWrite,
                            onResetWriteState = viewModel::resetWriteState,
                            onEjectDisk = viewModel::ejectSelectedDisk
                        )

                        AppDestination.TOOLS -> ToolsScreen(
                            uiState = uiState,
                            usbDevices = usbDevices,
                            storageVolumes = storageVolumes,
                            onRefreshDevices = { viewModel.refreshDevices(showToast = true) },
                            onRequestPermission = viewModel::requestUsbPermission,
                            onProbeDevice = viewModel::probeUsbDevice,
                            onSelectFormatDevice = viewModel::setFormatTargetDevice,
                            onFormatTypeChanged = viewModel::setFormatType,
                            onFormatLabelChanged = viewModel::setFormatLabel,
                            onFormatClusterSizeChanged = viewModel::setFormatClusterSize,
                            onRequestFormat = viewModel::requestFormatConfirmation,
                            onConfirmFormat = viewModel::performFormat,
                            onDismissFormat = viewModel::dismissFormatDialog,
                            onSelectVentoyDevice = viewModel::setVentoyTargetDevice,
                            onVentoyZipPicked = viewModel::onVentoyZipSelected,
                            onRequestVentoyDownload = { id -> viewModel.requestVentoyInstall(id, fromDownload = true) },
                            onRequestVentoyZip = { id -> viewModel.requestVentoyInstall(id, fromDownload = false) },
                            onConfirmVentoy = viewModel::confirmVentoyInstall,
                            onDismissVentoy = viewModel::dismissVentoyDialog,
                            onCancelVentoy = viewModel::cancelVentoyInstall,
                            onSha256FilePicked = viewModel::onSha256FileSelected,
                            onRecomputeSha256 = viewModel::recomputeSha256,
                            onCancelSha256 = viewModel::cancelSha256Check,
                            onExpectedSha256Changed = viewModel::onExpectedSha256Changed,
                            onCopiedSha256Message = viewModel::notifyMessage
                        )

                        AppDestination.GUIDE -> GuideScreen(
                            uiState = uiState,
                            onThemeModeChanged = viewModel::setThemeMode
                        )
                    }
                }
            }
        }
    }
}
