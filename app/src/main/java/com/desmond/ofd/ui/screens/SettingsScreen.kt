package com.desmond.ofd.ui.screens

import android.app.LocaleManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.LocaleList
import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.desmond.ofd.BuildConfig
import com.desmond.ofd.R
import com.desmond.ofd.ui.readableWidth
import com.desmond.ofd.update.UpdateChecker
import kotlinx.coroutines.launch
import java.util.Date
import java.util.Locale

private const val URL_DANIELSPRINGER = "https://roms.danielspringer.at/index.php?view=ota"
private const val URL_SOURCE = "https://github.com/suddenBook/OPlus_firmware_download"
private const val URL_LATEST_RELEASE = "$URL_SOURCE/releases/latest"

private data class LanguageOption(
    val tag: String,
    @param:StringRes val labelRes: Int,
)

/** Android's own settings store a whole locale such as zh-Hans-CN, so only language and script count. */
private fun LanguageOption.isChosen(chosen: LocaleList): Boolean =
    if (tag.isEmpty() || chosen.isEmpty) tag.isEmpty() && chosen.isEmpty
    else LocaleList.matchesLanguageAndScript(Locale.forLanguageTag(tag), chosen[0])

private val languageOptions = listOf(
    LanguageOption("", R.string.language_system),
    LanguageOption("en-US", R.string.language_english),
    LanguageOption("zh-Hans", R.string.language_simplified_chinese),
    LanguageOption("zh-Hant", R.string.language_traditional_chinese),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(modifier: Modifier = Modifier, vm: SettingsViewModel = viewModel { SettingsViewModel() }) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val updateState by vm.update.collectAsStateWithLifecycle()
    val localeManager = remember(ctx) { ctx.getSystemService(LocaleManager::class.java) }
    var chosenLanguages by remember(localeManager) { mutableStateOf(localeManager.applicationLocales) }
    val noBrowserMessage = stringResource(R.string.no_app_for_link)

    fun open(url: String) {
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        } catch (_: ActivityNotFoundException) {
            scope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar(noBrowserMessage)
            }
        }
    }

    fun setLanguage(tag: String) {
        val languages = if (tag.isBlank()) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tag)
        chosenLanguages = languages
        localeManager.applicationLocales = languages
    }

    Scaffold(
        modifier = modifier,
        topBar = { CenterAlignedTopAppBar(title = { Text(stringResource(R.string.nav_info)) }) },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .verticalScroll(rememberScrollState())
                .readableWidth(),
        ) {
            SectionHeader(stringResource(R.string.info_language))
            LanguageCard(
                chosen = chosenLanguages,
                onSelect = ::setLanguage,
            )

            Spacer(Modifier.height(16.dp))
            SectionHeader(stringResource(R.string.info_backends))
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column {
                    // Without a link, because the project has no public page.
                    ListItem(
                        supportingContent = { Text(stringResource(R.string.backend_realme_ota_summary)) },
                        shapes = rowShapes(),
                    ) {
                        Text("realme-ota")
                    }
                    HorizontalDivider()
                    LinkRow(
                        title = "danielspringer.at",
                        subtitle = stringResource(R.string.backend_danielspringer_summary),
                        onClick = { open(URL_DANIELSPRINGER) },
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
            SectionHeader(stringResource(R.string.info_about))
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column {
                    ListItem(supportingContent = { Text(BuildConfig.VERSION_NAME) }, shapes = rowShapes()) {
                        Text(stringResource(R.string.app_version))
                    }
                    HorizontalDivider()
                    UpdateRow(state = updateState, onCheck = vm::checkForUpdate)
                    HorizontalDivider()
                    LinkRow(
                        title = stringResource(R.string.source_code),
                        subtitle = URL_SOURCE,
                        onClick = { open(URL_SOURCE) },
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    val unread = (updateState as? UpdateUiState.Done)?.takeIf { it.isUnread }?.result
    if (unread is UpdateChecker.Result.Newer) {
        ReleasePageDialog(
            title = stringResource(R.string.info_new_version_available, unread.latestTag),
            text = unread.notes ?: stringResource(R.string.info_no_release_notes),
            onOpen = { open(unread.htmlUrl) },
            onClose = vm::closeDialog,
        )
    } else if (unread is UpdateChecker.Result.RateLimited) {
        ReleasePageDialog(
            title = stringResource(R.string.couldnt_check),
            text = rateLimitText(unread),
            onOpen = { open(URL_LATEST_RELEASE) },
            onClose = vm::closeDialog,
        )
    }
}

@Composable
private fun ReleasePageDialog(title: String, text: String, onOpen: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        // Release notes can be longer than the screen.
        text = { Text(text, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            TextButton(onClick = {
                onClose()
                onOpen()
            }) { Text(stringResource(R.string.info_open_release_page)) }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text(stringResource(R.string.dismiss)) }
        },
    )
}

/** Names the time at which GitHub answers again, as the phone's clock shows it. */
@Composable
private fun rateLimitText(limit: UpdateChecker.Result.RateLimited): String {
    val resetAt = limit.resetAt ?: return stringResource(R.string.info_rate_limited)
    val time = DateFormat.getTimeFormat(LocalContext.current).format(Date(resetAt * 1000))
    return stringResource(R.string.info_rate_limited_until, time)
}

@Composable
private fun LanguageCard(chosen: LocaleList, onSelect: (String) -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column {
            languageOptions.forEachIndexed { index, option ->
                LanguageRow(
                    option = option,
                    selected = option.isChosen(chosen),
                    onClick = { onSelect(option.tag) },
                )
                if (index != languageOptions.lastIndex) HorizontalDivider()
            }
        }
    }
}

@Composable
private fun LanguageRow(option: LanguageOption, selected: Boolean, onClick: () -> Unit) {
    ListItem(
        trailingContent = {
            if (selected) {
                Icon(
                    painter = painterResource(R.drawable.ic_check),
                    contentDescription = stringResource(R.string.state_selected),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        },
        modifier = Modifier.clickable(onClick = onClick),
        shapes = rowShapes(),
    ) {
        Text(stringResource(option.labelRes))
    }
}

@Composable
private fun UpdateRow(state: UpdateUiState, onCheck: () -> Unit) {
    val (subtitle, subtitleColor) = when (state) {
        UpdateUiState.Idle -> stringResource(R.string.info_tap_to_check) to MaterialTheme.colorScheme.onSurfaceVariant
        UpdateUiState.Checking -> stringResource(R.string.checking) to MaterialTheme.colorScheme.onSurfaceVariant
        is UpdateUiState.Done -> when (val result = state.result) {
            is UpdateChecker.Result.UpToDate -> stringResource(R.string.info_up_to_date) to MaterialTheme.colorScheme.primary
            is UpdateChecker.Result.Newer ->
                stringResource(R.string.info_new_version_short, result.latestTag) to MaterialTheme.colorScheme.primary
            is UpdateChecker.Result.RateLimited -> rateLimitText(result) to MaterialTheme.colorScheme.error
            is UpdateChecker.Result.Failed -> {
                val resources = LocalResources.current
                val reason = result.trouble?.let(resources::troubleText)
                    ?: stringResource(R.string.info_answer_unreadable)
                stringResource(R.string.info_check_failed, reason) to MaterialTheme.colorScheme.error
            }
        }
    }
    ListItem(
        supportingContent = {
            Text(subtitle, color = subtitleColor)
        },
        trailingContent = {
            if (state is UpdateUiState.Checking) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
            } else {
                Icon(
                    painter = painterResource(R.drawable.ic_refresh),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        },
        modifier = Modifier.clickable(enabled = state !is UpdateUiState.Checking, onClick = onCheck),
        shapes = rowShapes(),
    ) {
        Text(stringResource(R.string.info_check_for_updates))
    }
}

@Composable
private fun LinkRow(title: String, subtitle: String, onClick: () -> Unit) {
    ListItem(
        supportingContent = { Text(subtitle) },
        trailingContent = {
            Icon(
                painter = painterResource(R.drawable.ic_open_in_new),
                contentDescription = stringResource(R.string.open_externally),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        modifier = Modifier.clickable(onClick = onClick),
        shapes = rowShapes(),
    ) {
        Text(title)
    }
}

/** Rows touch each other and the edges of their card, so they keep square corners. */
@Composable
private fun rowShapes(): ListItemShapes = ListItemDefaults.shapes(shape = RectangleShape)

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
    )
}
