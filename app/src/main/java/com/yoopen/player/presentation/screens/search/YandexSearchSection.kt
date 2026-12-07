package com.yoopen.player.presentation.screens.search

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yoopen.player.presentation.components.SmartImage
import com.yoopen.player.presentation.viewmodel.PlayerViewModel
import com.yoopen.player.presentation.viewmodel.YandexViewModel
import com.yoopen.player.utils.formatDuration
import com.yoopen.yandex.YandexTrack
import com.yoopen.yandex.YandexUnauthorizedException
import kotlinx.coroutines.launch

/**
 * Yandex Music search section for the Search screen, mirroring
 * [SoulseekSearchSection]: a connection status bar with an account button,
 * a track list, and tap-to-play through [YandexViewModel] /
 * YandexPlaybackResolver (`ym_<id>`). Sign-in is manual OAuth token only —
 * no WebView, no "Sign in with Yandex" button.
 */
@Composable
fun YandexSearchSection(
    searchQuery: String,
    yandexViewModel: YandexViewModel,
    playerViewModel: PlayerViewModel,
    bottomPadding: Dp,
    modifier: Modifier = Modifier
) {
    val isConnected by yandexViewModel.isConnected.collectAsStateWithLifecycle()
    val accountLabel by yandexViewModel.accountLabel.collectAsStateWithLifecycle()
    val hasPlus by yandexViewModel.hasPlus.collectAsStateWithLifecycle()
    val isSearching by yandexViewModel.isSearching.collectAsStateWithLifecycle()
    val tracks by yandexViewModel.tracks.collectAsStateWithLifecycle()
    val error by yandexViewModel.error.collectAsStateWithLifecycle()

    var showAccountDialog by remember { mutableStateOf(false) }
    var playingTrackId by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        yandexViewModel.refreshAccountInfo()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        Spacer(modifier = Modifier.height(10.dp))

        // Connection status + Account button
        YandexStatusBar(
            isConnected = isConnected,
            accountLabel = accountLabel,
            hasPlus = hasPlus,
            onAccountClick = { showAccountDialog = true }
        )

        Spacer(modifier = Modifier.height(8.dp))

        // Searching progress bar
        if (isSearching) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp)
                    .height(3.dp)
                    .clip(CircleShape)
            )
        } else {
            Spacer(modifier = Modifier.height(6.dp))
        }

        error?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            )
        }

        if (!isConnected) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = bottomPadding),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(horizontal = 28.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MusicNote,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.65f),
                        modifier = Modifier.size(48.dp)
                    )
                    Text(
                        text = "Войдите в Яндекс Музыку",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Вставьте OAuth-токен, чтобы искать и слушать треки из Яндекс Музыки.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Button(
                        onClick = { showAccountDialog = true },
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text("Войти по токену")
                    }
                }
            }
        } else if (tracks.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = bottomPadding),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(horizontal = 28.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MusicNote,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.65f),
                        modifier = Modifier.size(48.dp)
                    )
                    Text(
                        text = when {
                            isSearching -> "Ищем треки в Яндекс Музыке..."
                            searchQuery.isBlank() -> "Поиск музыки в Яндекс Музыке"
                            else -> "Ничего не найдено"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = when {
                            isSearching -> "Результаты появятся ниже"
                            searchQuery.isBlank() -> "Введите исполнителя, альбом или трек и нажмите «Поиск»."
                            else -> "Попробуйте упростить запрос"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = 4.dp, bottom = bottomPadding + 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(
                    items = tracks,
                    key = { it.id }
                ) { track ->
                    YandexTrackCard(
                        track = track,
                        isResolving = playingTrackId == track.id,
                        onPlay = {
                            if (playingTrackId != null) return@YandexTrackCard
                            playingTrackId = track.id
                            scope.launch {
                                val song = yandexViewModel.resolveSong(track)
                                playingTrackId = null
                                if (song != null) {
                                    playerViewModel.playSongs(listOf(song), song, "Яндекс Музыка")
                                } else {
                                    playerViewModel.sendToast("Трек недоступен для воспроизведения")
                                }
                            }
                        }
                    )
                }
            }
        }
    }

    if (showAccountDialog) {
        YandexAccountDialog(
            isConnected = isConnected,
            accountLabel = accountLabel,
            yandexViewModel = yandexViewModel,
            onDismiss = { showAccountDialog = false }
        )
    }
}

@Composable
private fun YandexStatusBar(
    isConnected: Boolean,
    accountLabel: String?,
    hasPlus: Boolean,
    onAccountClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                if (isConnected) {
                    Icon(
                        imageVector = Icons.Rounded.CloudDone,
                        contentDescription = null,
                        tint = Color(0xFF4CAF50),
                        modifier = Modifier.size(20.dp)
                    )
                    Column {
                        Text(
                            text = "Яндекс Музыка подключена",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = buildString {
                                append(accountLabel ?: "аккаунт")
                                if (hasPlus) append(" • Плюс")
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else {
                    Icon(
                        imageVector = Icons.Rounded.CloudOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "Отключено от Яндекс Музыки",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            IconButton(onClick = onAccountClick, modifier = Modifier.size(38.dp)) {
                Icon(
                    imageVector = Icons.Rounded.Person,
                    contentDescription = "Аккаунт Яндекс Музыки",
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun YandexTrackCard(
    track: YandexTrack,
    isResolving: Boolean,
    onPlay: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClick = onPlay)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SmartImage(
                model = track.coverUrl,
                contentDescription = null,
                modifier = Modifier.size(46.dp),
                shape = RoundedCornerShape(14.dp)
            )

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = buildString {
                        append(track.artistsLine.ifBlank { "Unknown" })
                        if (!track.albumTitle.isNullOrBlank()) append(" • ${track.albumTitle}")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(5.dp))
                Text(
                    text = formatDuration(track.durationMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (isResolving) {
                CircularProgressIndicator(
                    modifier = Modifier.size(28.dp),
                    strokeWidth = 2.5.dp
                )
            } else {
                IconButton(
                    onClick = onPlay,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f))
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = "Слушать",
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

/**
 * Yandex sign-in: manual OAuth token only. No "Sign in with Yandex" button,
 * no WebView — the token is pasted in and validated against /account/status.
 * The stored token is never shown back (the field always starts empty).
 */
@Composable
private fun YandexAccountDialog(
    isConnected: Boolean,
    accountLabel: String?,
    yandexViewModel: YandexViewModel,
    onDismiss: () -> Unit
) {
    var token by remember { mutableStateOf("") }
    var showToken by remember { mutableStateOf(false) }
    var connecting by remember { mutableStateOf(false) }
    var connectError by remember { mutableStateOf<String?>(null) }
    val clipboardManager = LocalClipboardManager.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Яндекс Музыка") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (isConnected) {
                    Text(
                        text = "Подключено: ${accountLabel ?: "аккаунт"}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Text(
                    text = "Вставьте OAuth-токен своего аккаунта Яндекс Музыки. Токен хранится только в зашифрованном хранилище на этом устройстве.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(
                    onClick = {
                        uriHandler.openUri("https://github.com/MarshalX/yandex-music-api/discussions/513")
                    }
                ) {
                    Text("Как получить токен")
                }
                OutlinedTextField(
                    value = token,
                    onValueChange = {
                        token = it
                        connectError = null
                    },
                    label = { Text("OAuth token") },
                    placeholder = { Text("y0_AgA... OAuth token") },
                    singleLine = true,
                    visualTransformation = if (showToken) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = {
                            clipboardManager.getText()?.text?.let { token = it }
                        }) {
                            Icon(
                                imageVector = Icons.Rounded.ContentPaste,
                                contentDescription = "Вставить из буфера"
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                TextButton(onClick = { showToken = !showToken }) {
                    Text(if (showToken) "Скрыть токен" else "Показать токен")
                }
                connectError?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                if (isConnected) {
                    TextButton(onClick = {
                        yandexViewModel.disconnect()
                        onDismiss()
                    }) {
                        Text(
                            text = "Отключить",
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = token.isNotBlank() && !connecting,
                onClick = {
                    connecting = true
                    connectError = null
                    scope.launch {
                        val result = yandexViewModel.connect(token)
                        connecting = false
                        result
                            .onSuccess { onDismiss() }
                            .onFailure { e ->
                                connectError = when (e) {
                                    is YandexUnauthorizedException -> "Токен не принят — проверьте его и попробуйте снова"
                                    else -> "Не удалось подключиться"
                                }
                            }
                    }
                }
            ) {
                if (connecting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp
                    )
                } else {
                    Text("Connect with token")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Отмена")
            }
        }
    )
}
