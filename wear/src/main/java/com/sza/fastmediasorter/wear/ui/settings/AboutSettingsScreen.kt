package com.sza.fastmediasorter.wear.ui.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Text
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.data.wear.WearLogReportOutcome
import com.sza.fastmediasorter.wear.data.wear.WearLogReportRefusalReasons
import com.sza.fastmediasorter.wear.domain.model.WearFaceLinks
import com.sza.fastmediasorter.wear.domain.model.WearPortalLinks
import com.sza.fastmediasorter.wear.ui.common.WearLinkRow
import com.sza.fastmediasorter.wear.ui.common.WearListColumn
import com.sza.fastmediasorter.wear.ui.common.WearScreenScaffold
import com.sza.fastmediasorter.wear.ui.common.rememberWearListState
import com.sza.fastmediasorter.wear.ui.home.installOutcomeRes
import com.sza.fastmediasorter.wear.ui.testing.WearTestTags
import timber.log.Timber

@Composable
fun AboutSettingsScreen(
    viewModel: SettingsViewModel = hiltViewModel(),
    listState: ScalingLazyListState = rememberWearListState(positionKey = SettingsRoutes.ABOUT),
    installViewModel: PhoneAppInstallViewModel = hiltViewModel()
) {
    val installAvailable by installViewModel.isOfferAvailable.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val logReportState by viewModel.logReportState.collectAsStateWithLifecycle()
    val watchPortalState by viewModel.watchPortalState.collectAsStateWithLifecycle()
    val phonePortalState by viewModel.phonePortalState.collectAsStateWithLifecycle()

    WearScreenScaffold(
        contentPadding = PaddingValues(0.dp),
        scrollState = listState,
        positionIndicator = { PositionIndicator(listState) }
    ) {
        WearListColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            centered = true
        ) {
            item {
                Text(
                    text = stringResource(R.string.about),
                    style = MaterialTheme.typography.title2,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    textAlign = TextAlign.Center
                )
            }
            item { AboutLine(stringResource(R.string.about_app_description)) }
            item {
                Text(
                    text = stringResource(R.string.version, uiState.appVersion),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 2.dp)
                        .testTag(WearTestTags.WEAR_ABOUT_VERSION),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.caption1
                )
            }
            item {
                Text(
                    text = stringResource(R.string.build_number, uiState.buildNumber),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.caption1
                )
            }
            aboutCreditItems()
            aboutCompanionItems(installViewModel.isPlayInstall)
            // S3362: the two rows after Web Portal end on the paired phone - one hands it an address,
            // the other a log file - and both travel the content-transfer path. Web Portal goes with
            // them: a watch rarely has a browser, and its only fallback hint names "Open on phone".
            if (uiState.offersContentTransfer) {
                item {
                    WebPortalRow(
                        onOpened = viewModel::onWatchPortalOpened,
                        message = portalMessage(watchPortalState)
                    )
                }
                item {
                    WearLinkRow(
                        label = stringResource(R.string.about_web_portal_on_phone),
                        onClick = viewModel::openPortalOnPhone,
                        modifier = Modifier.testTag(WearTestTags.WEAR_ABOUT_WEB_PORTAL_ON_PHONE),
                        message = portalMessage(phonePortalState)
                    )
                }
                // S4011: the permanent way to the phone app once the one-time offer on Home is answered.
                if (installAvailable) {
                    item { InstallOnPhoneRow(installViewModel) }
                }
                item {
                    SendLogsRow(
                        state = logReportState,
                        onSend = viewModel::sendLogReport
                    )
                }
            }
        }
    }
}

/**
 * S4948: the author credit, the product page and the help address, above every link row (ABOUT-PAGE rule 3).
 *
 * Text only: the addresses stay readable on a watch with no browser, and nothing is contacted (rules 4 and 6).
 */
private fun ScalingLazyListScope.aboutCreditItems() {
    item {
        AboutLine(
            text = stringResource(R.string.about_author_line, WearPortalLinks.AUTHOR_NAME),
            modifier = Modifier.testTag(WearTestTags.WEAR_ABOUT_AUTHOR)
        )
    }
    item { AboutUrlText(WearPortalLinks.AUTHOR_SITE_URL) }
    item {
        AboutUrlLine(
            label = stringResource(R.string.about_official_site),
            url = WearPortalLinks.PRODUCT_SITE_URL
        )
    }
    item {
        AboutUrlLine(
            label = stringResource(R.string.about_help),
            url = WearPortalLinks.watchHelpUrl()
        )
    }
}

/**
 * S4949: names the phone app and the watch face, each with its address (ABOUT-PAGE rule 7), and then
 * offers the face's store row where the watch can install it.
 *
 * The two mentions show on every watch: unlike [WatchFaceRow] they are no store action, so the face
 * line stays below the face's minimum Android version too. Text only, as in [aboutCreditItems].
 */
private fun ScalingLazyListScope.aboutCompanionItems(fromPlay: Boolean) {
    item {
        AboutUrlLine(
            label = stringResource(R.string.about_phone_app_mention),
            url = WearPortalLinks.phoneAppAboutUrl(fromPlay),
            modifier = Modifier.testTag(WearTestTags.WEAR_ABOUT_PHONE_APP_MENTION)
        )
    }
    item {
        AboutUrlLine(
            label = stringResource(R.string.about_watch_face_mention),
            url = WearPortalLinks.watchFaceAboutUrl(fromPlay),
            modifier = Modifier.testTag(WearTestTags.WEAR_ABOUT_WATCH_FACE_MENTION)
        )
    }
    if (WearFaceLinks.isAvailableOn(Build.VERSION.SDK_INT)) {
        item { WatchFaceRow() }
    }
}

/** One centred caption line of the About list. */
@Composable
private fun AboutLine(
    text: String,
    modifier: Modifier = Modifier
) {
    Text(
        text = text,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.caption1
    )
}

/** Label and its text-only address kept in one list slot so they measure and scroll together. */
@Composable
private fun AboutUrlLine(
    label: String,
    url: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = label,
            modifier = Modifier.fillMaxWidth(),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.caption1
        )
        AboutUrlText(url = url, withPadding = false)
    }
}

/**
 * Renders a full URL in smaller muted text with zero-width break points after URL delimiters so
 * narrow round screens wrap between segments instead of splitting words; semantics keep the raw URL.
 */
@Composable
private fun AboutUrlText(
    url: String,
    modifier: Modifier = Modifier,
    withPadding: Boolean = true
) {
    val baseModifier = if (withPadding) {
        modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)
    } else {
        modifier.fillMaxWidth()
    }
    Text(
        text = formatUrlForWrap(url),
        modifier = baseModifier.semantics { contentDescription = url },
        color = MaterialTheme.colors.onSurfaceVariant,
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.caption2
    )
}

private fun formatUrlForWrap(url: String): String =
    url.replace(URL_BREAK_REGEX, "\u200B")

private val URL_BREAK_REGEX = Regex("(?<=://)(?!\\z)|(?<=[^:/]/)(?!\\z)|(?<=[?&])(?!\\z)")

/** S4011: opens the phone app's store page on the phone and says under itself what happened. */
@Composable
private fun InstallOnPhoneRow(viewModel: PhoneAppInstallViewModel) {
    val outcome by viewModel.outcome.collectAsStateWithLifecycle()
    WearLinkRow(
        label = stringResource(R.string.wear_companion_install_row),
        onClick = viewModel::installOnPhone,
        modifier = Modifier.testTag(WearTestTags.WEAR_ABOUT_INSTALL_ON_PHONE),
        message = outcome?.let { stringResource(installOutcomeRes(it)) }
    )
}

/**
 * S3362: the Web Portal row, apart from the screen so the list stays under detekt's length ceiling.
 *
 * The press opens the portal in the watch browser; whether one answered is handed back to the view
 * model, which turns a missing browser into the hint shown under the row.
 */
@Composable
private fun WebPortalRow(
    onOpened: (Boolean) -> Unit,
    message: String?
) {
    val context = LocalContext.current
    WearLinkRow(
        label = stringResource(R.string.about_web_portal),
        onClick = {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(WearPortalLinks.watchExchangeUrl()))
            val launched = try {
                context.startActivity(intent)
                true
            } catch (e: ActivityNotFoundException) {
                // Not swallowed: the verdict goes to the view model, which turns it into
                // the on-screen hint pointing at the row below.
                Timber.w(e, "No browser to open Wear web portal")
                false
            }
            onOpened(launched)
        },
        modifier = Modifier.testTag(WearTestTags.WEAR_ABOUT_WEB_PORTAL),
        message = message
    )
}

/**
 * S1802: the last row of the About list - sends the watch log to the paired phone.
 *
 * The outcome is shown under the row rather than in a dialog: the watch screen is small, and the
 * message has to be readable without leaving the screen the user just pressed on.
 */
@Composable
private fun SendLogsRow(
    state: WearLogReportState,
    onSend: () -> Unit
) {
    val sending = state is WearLogReportState.Sending
    val label = if (sending) {
        stringResource(R.string.about_send_logs_sending)
    } else {
        stringResource(R.string.about_send_logs)
    }

    // A Column, not two siblings: one ScalingLazyColumn item is a single slot, so a bare Chip and
    // Text stack on top of each other - the message rendered over the row until this was added.
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Chip(
            // A second press while sending would queue an identical report; the view model refuses
            // it too, so the guard survives even if this one is ever lost in a redesign.
            onClick = { if (!sending) onSend() },
            enabled = !sending,
            label = {
                Text(
                    text = label,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            colors = ChipDefaults.secondaryChipColors(),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(WearTestTags.WEAR_ABOUT_SEND_LOGS)
        )

        val message = (state as? WearLogReportState.Finished)?.outcome?.let { outcomeMessageRes(it) }
        if (message != null) {
            Text(
                text = stringResource(message),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.caption1
            )
        }
    }
}

/**
 * S2496: the sentence a portal row shows under itself, or null when it has nothing to say.
 *
 * A successful watch launch says nothing on purpose - the browser is already covering the screen, so
 * a message would only be read after coming back to a row the user has finished with.
 */
@Composable
private fun portalMessage(state: WearPortalLinkState): String? {
    val outcome = (state as? WearPortalLinkState.Finished)?.outcome ?: return null
    return stringResource(
        when (outcome) {
            WearPortalLinkOutcome.OPENED_ON_PHONE -> R.string.about_web_portal_phone_opened
            WearPortalLinkOutcome.NO_WATCH_BROWSER -> R.string.about_web_portal_no_browser
            WearPortalLinkOutcome.NO_CONNECTED_PHONE -> R.string.about_web_portal_no_phone
            WearPortalLinkOutcome.PHONE_FAILED -> R.string.about_web_portal_phone_failed
        }
    )
}

private fun outcomeMessageRes(outcome: WearLogReportOutcome): Int = when (outcome) {
    is WearLogReportOutcome.Delivered -> R.string.about_send_logs_sent
    is WearLogReportOutcome.NoConnectedPhone -> R.string.about_send_logs_no_phone
    is WearLogReportOutcome.PhoneDidNotAnswer -> R.string.about_send_logs_no_answer
    // A refusal is not always the notification one: the phone also refuses a payload it cannot read
    // or store, and telling the user to switch notifications on would then be plainly wrong.
    is WearLogReportOutcome.PhoneRefused ->
        if (outcome.reason == WearLogReportRefusalReasons.NOTIFICATIONS_DISABLED) {
            R.string.about_send_logs_notifications_off
        } else {
            R.string.about_send_logs_refused
        }
}
