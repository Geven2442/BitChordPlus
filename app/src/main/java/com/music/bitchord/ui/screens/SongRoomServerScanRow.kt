package com.music.bitchord.ui.screens

import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.music.bitchord.R
import com.music.bitchord.songroom.SongRoom
import com.music.bitchord.songroom.SongRoomServerLink

@Composable
internal fun SongRoomServerScanRow() {
    val context = LocalContext.current
    if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) return

    val title = stringResource(R.string.listen_together_scan_qr)
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val text = result.contents ?: return@rememberLauncherForActivityResult
        val link = SongRoomServerLink.parse(text)
        if (link != null) {
            SongRoom.offerServer(link)
        } else {
            Toast.makeText(context, R.string.songroom_far_bad, Toast.LENGTH_SHORT).show()
        }
    }
    RowDivider()
    SettingsRow(
        icon = Icons.Rounded.QrCodeScanner,
        title = title,
        onClick = {
            scanner.launch(
                ScanOptions().apply {
                    setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    setPrompt(title)
                    setBeepEnabled(false)
                },
            )
        },
    )
}
