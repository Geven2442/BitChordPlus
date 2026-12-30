package com.music.bitchord.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.music.bitchord.R
import com.music.bitchord.data.model.Song
import com.music.bitchord.songroom.AddAnswer
import com.music.bitchord.songroom.RoomNow
import com.music.bitchord.songroom.RoomRow
import com.music.bitchord.songroom.RoomSong
import com.music.bitchord.songroom.SongRoom
import com.music.bitchord.songroom.SongRoomClient
import com.music.bitchord.songroom.SongRoomGuests
import com.music.bitchord.songroom.SongRoomRelay
import com.music.bitchord.songroom.SongRoomServerLink
import com.music.bitchord.ui.components.IosSwitch
import com.music.bitchord.ui.components.PillTextField
import com.music.bitchord.ui.components.QrCode
import com.music.bitchord.ui.icons.SfIcons
import com.music.bitchord.ui.rememberIsForeground
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Settings' way in to the 點歌房, under Listen Together. */
@Composable
internal fun SongRoomSettingsRow() {
    val room by SongRoom.state.collectAsStateWithLifecycle()
    SettingsRow(
        icon = SfIcons.MusicMicrophone,
        title = stringResource(R.string.songroom),
        subtitle = if (room.open) {
            stringResource(R.string.songroom_open_count, room.guests.count { it.here })
        } else {
            stringResource(R.string.songroom_subtitle)
        },
        onClick = SongRoomClient::requestOpen,
    )
}

/** Runs [onOpen] when a link, the player or Settings asks for the room's page. */
@Composable
fun SongRoomOpener(onOpen: () -> Unit) {
    val asked by SongRoomClient.open.collectAsStateWithLifecycle()
    LaunchedEffect(asked) {
        if (asked) {
            onOpen()
            SongRoomClient.opened()
        }
    }
}

/**
 * The 點歌房 page: this phone's own room (its QR code, who is in it and what
 * they asked for), or, once a link was opened, the room this phone is a guest in.
 */
@Composable
fun SongRoomScreen(contentPadding: PaddingValues, modifier: Modifier = Modifier) {
    val guest by SongRoomClient.state.collectAsStateWithLifecycle()
    OfferedServer()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding),
    ) {
        if (guest.link != null) GuestPage(guest) else HostPage()
    }
}

// ---- This phone's own room ---------------------------------------------------------

@Composable
private fun ColumnScope.HostPage() {
    val room by SongRoom.state.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<String?>(null) }
    val foreground = rememberIsForeground()
    LaunchedEffect(Unit) { SongRoom.loadServer() }
    LaunchedEffect(room.open, foreground) {
        while (room.open && foreground) {
            SongRoom.refresh()
            delay(REFRESH_MS)
        }
    }

    SettingsPageTitle(stringResource(R.string.songroom))
    if (!room.open) {
        Text(
            text = stringResource(R.string.songroom_intro),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        Spacer(Modifier.height(20.dp))
        WideButton(
            text = stringResource(if (room.opening) R.string.songroom_opening else R.string.songroom_open_room),
            enabled = !room.opening,
            onClick = SongRoom::open,
        )
        if (room.failed) Note(stringResource(R.string.songroom_failed))
    } else {
        Invite(room)
    }

    SettingsGroup {
        val name = editing
        if (name == null) {
            SettingsRow(
                icon = SfIcons.Pencil,
                title = stringResource(R.string.songroom_name),
                value = room.name,
                onClick = { editing = room.name },
            )
        } else {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                PillTextField(
                    value = name,
                    onValueChange = { editing = it.take(24) },
                    placeholder = stringResource(R.string.songroom_name),
                    container = MaterialTheme.colorScheme.background,
                )
                TextButton(onClick = { SongRoom.rename(name); editing = null }) { Text(stringResource(R.string.save)) }
            }
        }
        RowDivider()
        SettingsRow(
            icon = SfIcons.Groups,
            title = stringResource(R.string.songroom_in_turn),
            subtitle = stringResource(R.string.songroom_in_turn_subtitle),
            trailing = { IosSwitch(checked = room.inTurn, onCheckedChange = SongRoom::setInTurn) },
            onClick = { SongRoom.setInTurn(!room.inTurn) },
        )
    }
    FarSettings(room.far)

    if (room.open) {
        SettingsGroup(header = stringResource(R.string.songroom_line), footer = stringResource(R.string.songroom_line_footer)) {
            if (room.rows.isEmpty()) {
                SettingsRow(icon = SfIcons.MusicNote, title = stringResource(R.string.songroom_line_empty))
            }
            room.rows.forEachIndexed { index, row ->
                if (index > 0) RowDivider()
                SongRow(row.song, stringResource(R.string.songroom_by, row.by, row.song.artist)) {
                    if (index > 0) SmallButton(SfIcons.PlayNext, stringResource(R.string.play_next)) { SongRoom.playNext(row.rid) }
                    SmallButton(SfIcons.Close, stringResource(R.string.songroom_remove)) { SongRoom.remove(row.rid) }
                }
            }
        }
        SettingsGroup(header = stringResource(R.string.songroom_people)) {
            if (room.guests.isEmpty()) {
                SettingsRow(icon = SfIcons.Person, title = stringResource(R.string.songroom_nobody))
            }
            room.guests.forEachIndexed { index, guest ->
                if (index > 0) RowDivider()
                SettingsRow(
                    icon = SfIcons.Person,
                    title = guest.name,
                    subtitle = if (guest.here) null else stringResource(R.string.songroom_away),
                    trailing = { TextButton(onClick = { SongRoom.kick(guest.id) }) { Text(stringResource(R.string.songroom_kick)) } },
                )
            }
        }
        Spacer(Modifier.height(24.dp))
        WideButton(stringResource(R.string.songroom_close), filled = false, onClick = SongRoom::close)
        Note(stringResource(R.string.songroom_footer))
    }
}

/** Letting guests in from any network, through a server this phone's owner runs. */
@Composable
private fun FarSettings(far: SongRoom.Far?) {
    val context = LocalContext.current
    val uris = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    var pasting by rememberSaveable { mutableStateOf<String?>(null) }
    // Not saved with the page: the key in it goes nowhere it isn't being shown.
    var sharing by remember { mutableStateOf<String?>(null) }
    sharing?.let { link ->
        AlertDialog(
            onDismissRequest = { sharing = null },
            title = { Text(stringResource(R.string.songroom_far_other)) },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                    QrCode(link, size = 232.dp, quietZone = 16.dp, solid = true)
                    Spacer(Modifier.height(14.dp))
                    Text(stringResource(R.string.songroom_far_other_text))
                }
            },
            confirmButton = { TextButton(onClick = { sharing = null }) { Text(stringResource(R.string.done)) } },
        )
    }
    SettingsGroup(footer = stringResource(R.string.songroom_far_footer)) {
        if (far != null) {
            SettingsRow(
                icon = SfIcons.Language,
                title = stringResource(R.string.songroom_far),
                subtitle = far.name + when (far.status) {
                    null -> ""
                    SongRoomRelay.Status.ON -> stringResource(R.string.songroom_far_on)
                    SongRoomRelay.Status.CONNECTING -> stringResource(R.string.songroom_far_connecting)
                    SongRoomRelay.Status.REFUSED -> stringResource(R.string.songroom_far_refused)
                    SongRoomRelay.Status.FULL -> stringResource(R.string.songroom_far_full)
                },
                trailing = { IosSwitch(checked = far.on, onCheckedChange = SongRoom::setFar) },
                onClick = { SongRoom.setFar(!far.on) },
            )
            RowDivider()
            SettingsRow(
                icon = SfIcons.Phone,
                title = stringResource(R.string.songroom_far_other),
                subtitle = stringResource(R.string.songroom_far_other_subtitle),
                onClick = { sharing = SongRoom.serverSetupLink() },
            )
            SongRoomServerScanRow()
            RowDivider()
            SettingsRow(
                icon = SfIcons.Trash,
                title = stringResource(R.string.songroom_far_forget),
                onClick = SongRoom::forgetServer,
            )
            return@SettingsGroup
        }
        SettingsRow(
            icon = SfIcons.Language,
            title = stringResource(R.string.songroom_far),
            subtitle = stringResource(R.string.songroom_far_none),
            onClick = { pasting = if (pasting == null) "" else null },
        )
        SongRoomServerScanRow()
        val text = pasting ?: return@SettingsGroup
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            PillTextField(
                value = text,
                onValueChange = { pasting = it.take(400) },
                placeholder = stringResource(R.string.songroom_far_paste),
                container = MaterialTheme.colorScheme.background,
            )
            Row {
                TextButton(
                    onClick = {
                        val link = SongRoomServerLink.parse(text)
                        if (link == null) {
                            say(context, context.getString(R.string.songroom_far_bad))
                        } else {
                            pasting = null
                            scope.launch { useServer(context, link) }
                        }
                    },
                ) { Text(stringResource(R.string.save)) }
                TextButton(onClick = { runCatching { uris.openUri(SERVER_GUIDE) } }) {
                    Text(stringResource(R.string.songroom_far_how))
                }
            }
        }
    }
}

/** A link from the server's own page asks first: it decides where this phone's rooms go. */
@Composable
private fun OfferedServer() {
    val room by SongRoom.state.collectAsStateWithLifecycle()
    val link = room.offered ?: return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = SongRoom::declineServer,
        title = { Text(stringResource(R.string.songroom_far_ask, link.name)) },
        text = { Text(stringResource(R.string.songroom_far_ask_text)) },
        confirmButton = {
            TextButton(onClick = { scope.launch { useServer(context, link) } }) { Text(stringResource(R.string.songroom_far_use)) }
        },
        dismissButton = { TextButton(onClick = SongRoom::declineServer) { Text(stringResource(R.string.cancel)) } },
    )
}

private suspend fun useServer(context: Context, link: SongRoomServerLink) {
    val kept = SongRoom.useServer(link)
    say(context, context.getString(if (kept) R.string.songroom_far_saved else R.string.songroom_far_not_saved))
}

@Composable
private fun ColumnScope.Invite(room: SongRoom.State) {
    val context = LocalContext.current
    val link = room.link
    if (link == null) {
        Note(stringResource(R.string.songroom_no_network))
        return
    }
    QrCode(link, modifier = Modifier.align(Alignment.CenterHorizontally), size = 232.dp, quietZone = 16.dp, solid = true)
    Spacer(Modifier.height(14.dp))
    Text(
        text = stringResource(
            when {
                room.showsFar && room.far?.status != SongRoomRelay.Status.ON -> R.string.songroom_scan_far_away
                room.showsFar -> R.string.songroom_scan_far
                room.way?.hotspot == true -> R.string.songroom_scan_hotspot
                else -> R.string.songroom_scan
            },
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp),
    )
    Text(
        text = link.removePrefix("http://").removePrefix("https://"),
        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.onBackground,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
    )
    // Guests may be on this phone's Wi-Fi, on its hotspot, or somewhere else.
    val far = room.far?.link != null
    if (room.ways.size + (if (far) 1 else 0) > 1) {
        Row(Modifier.align(Alignment.CenterHorizontally), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (far) {
                Chip(stringResource(R.string.songroom_any_network), selected = room.showsFar) { SongRoom.pickWay(SongRoom.FAR) }
            }
            room.ways.take(if (far) 2 else 3).forEach { way ->
                Chip(
                    text = stringResource(if (way.hotspot) R.string.songroom_hotspot else R.string.songroom_wifi),
                    selected = !room.showsFar && way == room.way,
                    onClick = { SongRoom.pickWay(way.address) },
                )
            }
        }
        Spacer(Modifier.height(10.dp))
    }
    Row(Modifier.align(Alignment.CenterHorizontally), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Chip(stringResource(R.string.songroom_copy), selected = false) {
            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("BitChord+", link))
            say(context, context.getString(R.string.songroom_copied))
        }
        Chip(stringResource(R.string.share), selected = false) {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, context.getString(if (room.showsFar) R.string.songroom_share_far else R.string.songroom_share_text, room.name, link))
            runCatching { context.startActivity(Intent.createChooser(send, null)) }
        }
    }
}

// ---- As a guest ---------------------------------------------------------------------

@Composable
private fun ColumnScope.GuestPage(state: SongRoomClient.State) {
    val scope = rememberCoroutineScope()
    val foreground = rememberIsForeground()
    LaunchedEffect(state.link, state.joined, foreground) {
        while (state.joined && foreground) {
            SongRoomClient.refresh()
            delay(REFRESH_MS)
        }
    }

    SettingsPageTitle(state.view?.room ?: stringResource(R.string.songroom))
    val problem = when (state.problem) {
        "gone" -> stringResource(R.string.songroom_gone)
        "kicked" -> stringResource(R.string.songroom_kicked)
        "offline" -> stringResource(if (state.far) R.string.songroom_offline_far else R.string.songroom_offline)
        else -> null
    }
    if (problem != null) Note(problem)
    val over = state.problem == "gone" || state.problem == "kicked"

    if (!state.joined) {
        if (!over) {
            var name by rememberSaveable { mutableStateOf(SongRoomClient.lastName()) }
            var joining by remember { mutableStateOf(false) }
            val join = {
                if (name.isNotBlank() && !joining) {
                    joining = true
                    scope.launch { SongRoomClient.join(name); joining = false }
                }
            }
            Text(
                text = stringResource(R.string.songroom_guest_intro),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            PillTextField(
                value = name,
                onValueChange = { name = it.take(SongRoomGuests.MAX_NAME) },
                placeholder = stringResource(R.string.songroom_your_name),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { join() }),
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            )
            WideButton(stringResource(R.string.songroom_join), enabled = name.isNotBlank() && !joining) { join() }
        }
        Spacer(Modifier.height(12.dp))
        WideButton(stringResource(R.string.songroom_leave), filled = false, onClick = SongRoomClient::leave)
        return
    }

    val view = state.view
    view?.now?.let { NowPlaying(it) }
    GuestSearch()
    SettingsGroup(
        header = stringResource(R.string.songroom_line),
        footer = stringResource(R.string.songroom_menu_hint),
    ) {
        val rows = view?.queue.orEmpty()
        if (rows.isEmpty()) SettingsRow(icon = SfIcons.MusicNote, title = stringResource(R.string.songroom_line_empty))
        rows.forEachIndexed { index: Int, row: RoomRow ->
            if (index > 0) RowDivider()
            SongRow(row.song, stringResource(R.string.songroom_by, row.by, row.song.artist)) {
                if (row.mine) {
                    SmallButton(SfIcons.Close, stringResource(R.string.songroom_remove)) {
                        scope.launch { SongRoomClient.remove(row.rid) }
                    }
                }
            }
        }
    }
    Spacer(Modifier.height(24.dp))
    WideButton(stringResource(R.string.songroom_leave), filled = false, onClick = SongRoomClient::leave)
}

@Composable
private fun NowPlaying(now: RoomNow) {
    SettingsGroup(header = stringResource(R.string.songroom_now)) {
        SongRow(
            now.song,
            now.by?.let { stringResource(R.string.songroom_by, it, now.song.artist) } ?: now.song.artist,
        )
    }
}

@Composable
private fun ColumnScope.GuestSearch() {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var query by rememberSaveable { mutableStateOf("") }
    var videos by rememberSaveable { mutableStateOf(false) }
    var found by remember { mutableStateOf<List<RoomSong>?>(null) }
    var searching by remember { mutableStateOf(false) }
    val sender = rememberSongSender()

    LaunchedEffect(query, videos) {
        found = null
        if (query.isBlank()) { searching = false; return@LaunchedEffect }
        searching = true
        delay(500)
        found = SongRoomClient.search(query, videos).orEmpty()
        searching = false
    }
    Spacer(Modifier.height(18.dp))
    PillTextField(
        value = query,
        onValueChange = { query = it.take(120) },
        placeholder = stringResource(R.string.songroom_search),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        modifier = Modifier.padding(horizontal = 20.dp),
    )
    if (query.isBlank()) return
    Row(Modifier.padding(horizontal = 20.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Chip(stringResource(R.string.songroom_songs), selected = !videos) { videos = false }
        Chip(stringResource(R.string.songroom_videos), selected = videos) { videos = true }
    }
    if (searching) {
        CircularProgressIndicator(
            strokeWidth = 2.dp,
            modifier = Modifier.align(Alignment.CenterHorizontally).padding(16.dp).size(24.dp),
        )
        return
    }
    val songs = found ?: return
    if (songs.isEmpty()) return Note(stringResource(R.string.songroom_nothing))
    SettingsGroup(topSpacing = 0.dp) {
        songs.forEachIndexed { index, song ->
            if (index > 0) RowDivider()
            SongRow(song, listOfNotNull(song.artist, song.dur).filter { it.isNotBlank() }.joinToString(" · ")) {
                SmallButton(SfIcons.Add, stringResource(R.string.songroom_add, song.title)) { scope.launch { sender(song) } }
            }
        }
    }
}

/**
 * Sends a song to the room this phone is a guest in and says what came of it,
 * asking first about one that is already waiting.
 */
@Composable
private fun rememberSongSender(): suspend (RoomSong) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var again by remember { mutableStateOf<Pair<RoomSong, AddAnswer>?>(null) }
    again?.let { (song, answer) ->
        AlertDialog(
            onDismissRequest = { again = null },
            text = { Text(stringResource(R.string.songroom_dup, song.title, answer.by.orEmpty())) },
            confirmButton = {
                TextButton(onClick = {
                    again = null
                    scope.launch { say(context, answerText(context, SongRoomClient.add(song, force = true))) }
                }) { Text(stringResource(R.string.songroom_add_anyway)) }
            },
            dismissButton = { TextButton(onClick = { again = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    return { song ->
        val answer = SongRoomClient.add(song)
        if (answer?.status == "dup") again = song to answer else say(context, answerText(context, answer))
    }
}

/** From a song's menu: over to the room, without leaving the page it was found on. */
suspend fun sendToSongRoom(context: Context, song: Song) {
    val portable = SongRoomClient.portable(song) ?: return say(context, context.getString(R.string.songroom_not_portable))
    val answer = SongRoomClient.add(portable)
    say(
        context,
        if (answer?.status == "dup") {
            context.getString(R.string.songroom_dup_short, answer.by.orEmpty())
        } else {
            answerText(context, answer)
        },
    )
}

private fun answerText(context: Context, answer: AddAnswer?): String = when (answer?.status) {
    "ok" -> if (answer.ahead > 0) context.getString(R.string.songroom_added, answer.ahead) else context.getString(R.string.songroom_added_first)
    "full" -> context.getString(R.string.songroom_full)
    null -> context.getString(
        if (SongRoomClient.state.value.far) R.string.songroom_offline_far else R.string.songroom_offline,
    )
    else -> context.getString(R.string.songroom_busy)
}

private fun say(context: Context, text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

// ---- Pieces ---------------------------------------------------------------------------

@Composable
private fun SongRow(song: RoomSong, subtitle: String, actions: @Composable () -> Unit = {}) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            model = song.art,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(7.dp)).background(MaterialTheme.colorScheme.outline),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = song.title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        actions()
    }
}

@Composable
private fun SmallButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(icon, contentDescription = label, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun WideButton(text: String, filled: Boolean = true, enabled: Boolean = true, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .height(50.dp)
            .clip(CircleShape)
            .background(if (filled) scheme.primary.copy(alpha = if (enabled) 1f else 0.4f) else scheme.surfaceVariant)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = MaterialTheme.typography.titleMedium, color = if (filled) scheme.onPrimary else scheme.onSurface)
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .height(38.dp)
            .clip(CircleShape)
            .background(if (selected) scheme.primary else scheme.surfaceVariant)
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge, color = if (selected) scheme.onPrimary else scheme.onSurface)
    }
}

@Composable
private fun Note(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
    )
}

private const val REFRESH_MS = 2_500L
private const val SERVER_GUIDE = "https://geven2442.github.io/BitChordPlus/songroom/"
