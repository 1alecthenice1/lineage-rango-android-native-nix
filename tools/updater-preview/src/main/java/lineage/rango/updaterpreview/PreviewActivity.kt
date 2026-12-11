package lineage.rango.updaterpreview

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.lineageos.updater.R
import org.lineageos.updater.rango.Everforest
import org.lineageos.updater.rango.LocalWhatsNewLoader
import org.lineageos.updater.rango.RangoBuild
import org.lineageos.updater.rango.RangoCheck
import org.lineageos.updater.rango.RangoCheckState
import org.lineageos.updater.rango.RangoChoice
import org.lineageos.updater.rango.RangoDialog
import org.lineageos.updater.rango.RangoDivider
import org.lineageos.updater.rango.RangoSection
import org.lineageos.updater.rango.RangoSettingsPage
import org.lineageos.updater.rango.RangoSwitch
import org.lineageos.updater.rango.RangoOffer
import org.lineageos.updater.rango.RangoTheme
import org.lineageos.updater.rango.RangoUpdatesScreen
import org.lineageos.updater.rango.WhatsNewLoader
import org.lineageos.updater.updates.action.UpdateAction
import org.lineageos.updater.updates.action.UpdateActionType as T
import org.lineageos.updater.updates.action.UpdateActions
import org.lineageos.updater.updates.state.ProgressState
import org.lineageos.updater.updates.state.UpdateItemState

/** Fake states for the real screen (steps/updater-preview.sh). Tap a chip at the bottom; "?s=N" via intent extra "s". */
class PreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val notes = assets.open("whatsnew.md").use { String(it.readBytes()) }
        val start = intent.getIntExtra("s", 1)
        setContent {
            var s by remember { mutableIntStateOf(start.coerceIn(0, scenarios.size - 1)) }
            val sc = scenarios[s]
            CompositionLocalProvider(LocalWhatsNewLoader provides WhatsNewLoader { Thread.sleep(400); notes }) {
                RangoTheme {
                    Box(Modifier.fillMaxSize()) {
                        if (sc.name == "Settings") FakeSettings(onBack = { s = 1 }) else RangoUpdatesScreen(
                            title = sc.title,
                            current = current,
                            check = sc.check,
                            offers = sc.offers,
                            onBack = { finish() },
                            onCheck = { toast("check") },
                            onAction = { a, id -> toast("${a.type} on $id") },
                            onLocalUpdate = { toast("local update") },
                            onPreferences = { s = scenarios.indexOfFirst { it.name == "Settings" } },
                        )
                        if (sc.name == "Dialog") RangoDialog(
                            title = "Install update",
                            text = AnnotatedString("Build 30 will be installed in the background. The phone stays usable; restart when it's done."),
                            showDismiss = true,
                            onConfirm = { toast("confirmed") },
                            onDismiss = { s = 3 },
                        )
                        Row(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .windowInsetsPadding(WindowInsets.navigationBars)
                                .background(Everforest.bgDim)
                                .horizontalScroll(rememberScrollState())
                                .padding(6.dp),
                        ) {
                            scenarios.forEachIndexed { i, x ->
                                Text(
                                    x.name,
                                    color = if (i == s) Everforest.bg else Everforest.fg,
                                    fontSize = 12.sp,
                                    modifier = Modifier
                                        .padding(3.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (i == s) Everforest.green else Everforest.bgRaised)
                                        .clickable { s = i }
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()
}

@Composable
private fun FakeSettings(onBack: () -> Unit) {
    var auto by remember { mutableStateOf(true) }
    var every by remember { mutableIntStateOf(1) }
    var stream by remember { mutableStateOf(true) }
    var metered by remember { mutableStateOf(true) }
    var perf by remember { mutableStateOf(false) }
    RangoSettingsPage(title = "Update settings", onBack = onBack) {
        RangoSection("Background sync") {
            RangoSwitch("Auto updates check", "Check for updates automatically", auto, { auto = it })
            RangoDivider()
            RangoChoice("Auto updates check interval", listOf(0 to "Daily", 1 to "Weekly", 2 to "Monthly"), every, { every = it }, enabled = auto)
        }
        RangoSection("Download & install") {
            RangoSwitch("Stream updates", "Install without downloading the whole update first", stream, { stream = it })
            RangoDivider()
            RangoSwitch("Metered network warning", "Warn before downloading on a metered connection", metered, { metered = it })
            RangoDivider()
            RangoSwitch("Prioritize update process", "Install faster, the phone may feel slower meanwhile", perf, { perf = it })
        }
    }
}

private class Scenario(val name: String, val title: String, val check: RangoCheck, val offers: List<RangoOffer>)

private val current = RangoBuild(29, "24.0", "17", "6 Dec 2026", "5 October 2026")
private val now = System.currentTimeMillis()
private val idle = RangoCheck(RangoCheckState.IDLE, now - 4 * 60_000, true)

private fun item(
    id: String = "b30", status: String = "", progress: ProgressState? = null, downloaded: Boolean = false,
    primary: UpdateAction, secondary: UpdateAction? = null, overflow: List<UpdateAction> = emptyList(),
    note: Int = R.string.list_full_install,
) = UpdateItemState(
    downloadId = id, isLocal = downloaded, buildDate = "7 Dec 2026", buildVersion = "LineageOS 24.0",
    status = status, fileSize = "2.13 GB", androidUpdateInfo = "", securityUpdate = "5 November 2026",
    installNote = note, progress = progress,
    actions = UpdateActions(primary, secondary, overflow),
)

private fun offer(i: UpdateItemState, n: Int = 30) =
    RangoOffer(i, n, "https://example/lineage-rango-2026-12-07-build$n-ota.md", isLocalFile = false)

private val scenarios = listOf(
    Scenario("Up to date", "System updates", idle, emptyList()),
    Scenario("New build", "System updates", idle, listOf(
        offer(item(primary = UpdateAction(T.START_DOWNLOAD), overflow = listOf(UpdateAction(T.SHOW_INFO)))),
        offer(item(id = "b29", primary = UpdateAction(T.START_DOWNLOAD)), n = 29),
    )),
    Scenario("Downloading", "System updates", idle, listOf(
        offer(item(status = "Downloading", progress = ProgressState.Determinate(42f, "912 MB of 2.13 GB", "3 minutes left"),
            primary = UpdateAction(T.PAUSE_DOWNLOAD), secondary = UpdateAction(T.CANCEL_DOWNLOAD))),
    )),
    Scenario("Ready", "System updates", idle, listOf(
        offer(item(status = "Download complete", downloaded = true, primary = UpdateAction(T.START_INSTALL),
            overflow = listOf(UpdateAction(T.EXPORT), UpdateAction(T.DELETE)))),
    )),
    Scenario("Installing", "Installing system update", idle, listOf(
        offer(item(status = "Installing update", downloaded = true, progress = ProgressState.Determinate(67f, "", ""),
            primary = UpdateAction(T.PAUSE_INSTALL), secondary = UpdateAction(T.CANCEL_INSTALL))),
    )),
    Scenario("Reboot", "Update installed", idle, listOf(
        offer(item(status = "Update installed", downloaded = true, primary = UpdateAction(T.REBOOT))),
    )),
    Scenario("Dialog", "System updates", idle, listOf(
        offer(item(status = "Download complete", downloaded = true, primary = UpdateAction(T.START_INSTALL))),
    )),
    Scenario("Settings", "", idle, emptyList()),
    Scenario("Checking", "System updates", RangoCheck(RangoCheckState.CHECKING, now - 3_600_000, true), emptyList()),
    Scenario("Offline", "System updates", RangoCheck(RangoCheckState.NO_INTERNET, now - 3_600_000, false), emptyList()),
    Scenario("Error", "System updates", RangoCheck(RangoCheckState.ERROR, now - 3_600_000, true), emptyList()),
)
