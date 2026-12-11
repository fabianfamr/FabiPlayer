package com.fabian.player.presentation.components

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.annotation.ArrayRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import com.fabian.player.BuildConfig
import com.fabian.player.R
import com.fabian.player.ui.theme.RoundedSans

data class ChangelogSection(
    @StringRes val titleRes: Int,
    @ArrayRes val itemsRes: Int
)

data class ChangelogVersion(
    val version: String,
    val date: String,
    val sections: List<ChangelogSection>
)

@Composable
private fun changelogVersions(): List<ChangelogVersion> = listOf(
    ChangelogVersion(
        version = "0.9.13",
        date = "2026-12-11",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_saneamiento, R.array.presentation_batch_g_changelog_v0913_fixes)
        )
    ),
    ChangelogVersion(
        version = "0.9.12",
        date = "2026-12-10",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_saneamiento, R.array.presentation_batch_g_changelog_v0912_fixes)
        )
    ),
    ChangelogVersion(
        version = "0.9.11",
        date = "2026-12-04",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v0911_improvements)
        )
    ),
    ChangelogVersion(
        version = "0.9.10",
        date = "2026-12-03",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_saneamiento, R.array.presentation_batch_g_changelog_v0910_fixes)
        )
    ),
    ChangelogVersion(
        version = "0.9.9",
        date = "2026-12-03",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v099_improvements),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_performance, R.array.presentation_batch_g_changelog_v099_performance)
        )
    ),
    ChangelogVersion(
        version = "0.9.8",
        date = "2026-12-02",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v098_improvements)
        )
    ),
    ChangelogVersion(
        version = "0.9.7",
        date = "2026-12-02",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_saneamiento, R.array.presentation_batch_g_changelog_v097_fixes)
        )
    ),
    ChangelogVersion(
        version = "0.9.6",
        date = "2026-12-02",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_saneamiento, R.array.presentation_batch_g_changelog_v096_fixes),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v096_improvements)
        )
    ),
    ChangelogVersion(
        version = "0.9.5",
        date = "2026-12-02",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_saneamiento, R.array.presentation_batch_g_changelog_v095_fixes),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v095_improvements)
        )
    ),
    ChangelogVersion(
        version = "0.9.4",
        date = "2026-12-02",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v094_improvements),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_saneamiento, R.array.presentation_batch_g_changelog_v094_fixes)
        )
    ),
    ChangelogVersion(
        version = "0.9.3",
        date = "2026-12-01",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v093_improvements),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_saneamiento, R.array.presentation_batch_g_changelog_v093_fixes),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_under_the_hood, R.array.presentation_batch_g_changelog_v093_under_the_hood)
        )
    ),
    ChangelogVersion(
        version = "0.9.2",
        date = "2026-12-01",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v092_improvements)
        )
    ),
    ChangelogVersion(
        version = "0.9.1",
        date = "2026-12-01",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v091_improvements)
        )
    ),
    ChangelogVersion(
        version = "0.9.0",
        date = "2026-12-01",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v0810_improvements),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_under_the_hood, R.array.presentation_batch_g_changelog_v0810_under_the_hood)
        )
    ),
    ChangelogVersion(
        version = "0.8.9",
        date = "2026-11-30",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_saneamiento, R.array.presentation_batch_g_changelog_v089_saneamiento),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_nuevas_funciones, R.array.presentation_batch_g_changelog_v089_nuevas_funciones),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_quitar_no_visibles, R.array.presentation_batch_g_changelog_v089_quitar_no_visibles),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_incompatibilidades, R.array.presentation_batch_g_changelog_v089_incompatibilidades),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_performance, R.array.presentation_batch_g_changelog_v089_performance)
        )
    ),
    ChangelogVersion(
        version = "0.8.7",
        date = "2026-11-30",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v087_improvements),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_under_the_hood, R.array.presentation_batch_g_changelog_v087_under_the_hood)
        )
    ),
    ChangelogVersion(
        version = "0.8.6",
        date = "2026-11-30",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v086_improvements),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_under_the_hood, R.array.presentation_batch_g_changelog_v086_under_the_hood)
        )
    ),
    ChangelogVersion(
        version = "0.8.5",
        date = "2026-11-30",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v085_improvements),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_under_the_hood, R.array.presentation_batch_g_changelog_v085_under_the_hood)
        )
    ),
    ChangelogVersion(
        version = "0.8.4",
        date = "2026-11-30",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v084_improvements),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_under_the_hood, R.array.presentation_batch_g_changelog_v084_under_the_hood)
        )
    ),
    ChangelogVersion(
        version = "0.8.3",
        date = "2026-11-30",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v083_improvements),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_under_the_hood, R.array.presentation_batch_g_changelog_v083_under_the_hood)
        )
    ),
    ChangelogVersion(
        version = "0.8.2",
        date = "2026-11-29",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v082_improvements),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_under_the_hood, R.array.presentation_batch_g_changelog_v082_under_the_hood)
        )
    ),
    ChangelogVersion(
        version = "0.8.1",
        date = "2026-11-29",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v081_improvements)
        )
    ),
    ChangelogVersion(
        version = "0.8.0",
        date = "2026-11-29",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_whats_new, R.array.presentation_batch_g_changelog_v080_whats_new),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_under_the_hood, R.array.presentation_batch_g_changelog_v080_under_the_hood)
        )
    ),
    ChangelogVersion(
        version = "0.7.9",
        date = "2026-11-29",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v079_improvements),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_under_the_hood, R.array.presentation_batch_g_changelog_v079_under_the_hood)
        )
    ),
    ChangelogVersion(
        version = "0.7.3",
        date = "2026-11-28",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_whats_new, R.array.presentation_batch_g_changelog_v073_whats_new),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v073_improvements)
        )
    ),
    ChangelogVersion(
        version = "0.7.2",
        date = "2026-11-27",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v072_improvements),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_under_the_hood, R.array.presentation_batch_g_changelog_v072_under_the_hood)
        )
    ),
    ChangelogVersion(
        version = "0.7.1",
        date = "2026-11-26",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v071_improvements),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_under_the_hood, R.array.presentation_batch_g_changelog_v071_under_the_hood)
        )
    ),
    ChangelogVersion(
        version = "0.7.0",
        date = "2026-11-25",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_whats_new, R.array.presentation_batch_g_changelog_v070_whats_new),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v070_improvements)
        )
    ),
    ChangelogVersion(
        version = "0.2.0",
        date = "2026-07-12",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_whats_new, R.array.presentation_batch_g_changelog_v020_whats_new),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_improvements, R.array.presentation_batch_g_changelog_v020_improvements),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_under_the_hood, R.array.presentation_batch_g_changelog_v020_under_the_hood)
        )
    ),
    ChangelogVersion(
        version = "0.1.0",
        date = "2026-06-09",
        sections = listOf(
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_initial_release, R.array.presentation_batch_g_changelog_070_whats_new),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_removed_for_foss, R.array.presentation_batch_g_changelog_070_improvements),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_release_readiness, R.array.presentation_batch_g_changelog_070_fixes),
            ChangelogSection(R.string.presentation_batch_g_changelog_sec_security_privacy, R.array.presentation_batch_g_changelog_070_added)
        )
    )
)

@Composable
fun ChangelogDialog(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val changelogUrl = "https://github.com/fabianfamr/FabiPlayer"
    val changelog = changelogVersions()
    val currentVersionEntry = remember(changelog) {
        changelog.firstOrNull { it.version == BuildConfig.VERSION_NAME } ?: changelog.first()
    }
    var showFullChangelog by rememberSaveable { mutableStateOf(false) }

    Dialog(
        onDismissRequest = {
            if (showFullChangelog) {
                showFullChangelog = false
            } else {
                onDismissRequest()
            }
        },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        BackHandler(enabled = showFullChangelog) {
            showFullChangelog = false
        }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 20.dp),
            contentAlignment = Alignment.Center
        ) {
            val dialogMaxHeight = minOf(maxHeight, 680.dp)
            Surface(
                modifier = modifier
                    .fillMaxWidth()
                    .widthIn(max = 500.dp)
                    .heightIn(max = dialogMaxHeight),
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                tonalElevation = 6.dp
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 24.dp, end = 24.dp, top = 22.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.fabiplayer_base_monochrome),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(26.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = stringResource(
                                if (showFullChangelog) {
                                    R.string.presentation_batch_g_changelog_title
                                } else {
                                    R.string.presentation_batch_g_changelog_whats_new_title
                                }
                            ),
                            fontFamily = RoundedSans,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    if (showFullChangelog) {
                        LazyColumn(
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(22.dp)
                        ) {
                            items(changelog, key = { it.version }) { version ->
                                ChangelogVersionItem(version = version)
                            }
                            item(key = "changelog_github_link") {
                                Box(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentAlignment = Alignment.Center
                                ) {
                                    TextButton(
                                        onClick = { openUrl(context, changelogUrl) },
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("changelog_github_button")
                                    ) {
                                        Icon(
                                            painter = painterResource(id = R.drawable.github),
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(text = stringResource(R.string.presentation_batch_g_changelog_view_github))
                                    }
                                }
                            }
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            item(key = "current_version_header") {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    VersionBadge(versionNumber = currentVersionEntry.version)
                                    Spacer(modifier = Modifier.weight(1f))
                                    Text(
                                        text = currentVersionEntry.date,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            items(
                                items = currentVersionEntry.sections,
                                key = { it.itemsRes }
                            ) { section ->
                                ChangelogCategory(section = section)
                            }
                            item(key = "view_full_changelog") {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 4.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    TextButton(
                                        onClick = { showFullChangelog = true },
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("view_full_changelog_button")
                                    ) {
                                        Text(
                                            text = stringResource(R.string.presentation_batch_g_changelog_view_full),
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Medium
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 18.dp),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (showFullChangelog) {
                            TextButton(
                                onClick = { showFullChangelog = false },
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("changelog_back_button")
                            ) {
                                Text(text = stringResource(R.string.presentation_batch_g_changelog_back))
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Button(
                            onClick = onDismissRequest,
                            shape = CircleShape,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("changelog_close_button")
                        ) {
                            Text(text = stringResource(R.string.presentation_batch_g_changelog_close))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ChangelogBottomSheet(
    modifier: Modifier = Modifier,
    onDismissRequest: () -> Unit = {}
) {
    ChangelogDialog(
        onDismissRequest = onDismissRequest,
        modifier = modifier
    )
}

@Composable
fun ChangelogVersionItem(version: ChangelogVersion) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            VersionBadge(versionNumber = version.version)
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = version.date,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            version.sections.forEach { section ->
                ChangelogCategory(section = section)
            }
        }
    }
}

@Composable
fun ChangelogCategory(section: ChangelogSection) {
    val items = stringArrayResource(section.itemsRes).toList()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(22.dp),
        tonalElevation = 6.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(section.titleRes),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary
            )

            items.forEachIndexed { index, item ->
                Row(
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .size(8.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape)
                    )
                    val linkColor = MaterialTheme.colorScheme.primary
                    val annotatedText = buildAnnotatedString {
                        val mentionRegex = Regex("@(\\w+)")
                        var lastIndex = 0
                        mentionRegex.findAll(item).forEach { match ->
                            append(item.substring(lastIndex, match.range.first))
                            val username = match.groupValues[1]
                            withLink(
                                LinkAnnotation.Url(
                                    url = "https://github.com/$username",
                                    styles = TextLinkStyles(
                                        style = SpanStyle(color = linkColor)
                                    )
                                )
                            ) {
                                append(match.value)
                            }
                            lastIndex = match.range.last + 1
                        }
                        if (lastIndex < item.length) {
                            append(item.substring(lastIndex))
                        }
                    }
                    Text(
                        text = annotatedText,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                if (index != items.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 10.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                    )
                }
            }
        }
    }
}

@Composable
fun VersionBadge(
    versionNumber: String
) {
    Box(
        modifier = Modifier
            .background(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = CircleShape
            )
    ) {
        Text(
            modifier = Modifier.padding(vertical = 6.dp, horizontal = 12.dp),
            text = versionNumber,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold
        )
    }
}

private fun openUrl(context: Context, url: String) {
    val uri = try { url.toUri() } catch (_: Throwable) { url.toUri() }
    val intent = Intent(Intent.ACTION_VIEW, uri)
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
    }
}
