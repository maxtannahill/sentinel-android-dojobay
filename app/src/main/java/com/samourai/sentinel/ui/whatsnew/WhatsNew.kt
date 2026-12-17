package com.samourai.sentinel.ui.whatsnew

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import com.samourai.sentinel.ui.views.screenshotsBlocked
import timber.log.Timber
import java.io.IOException

/**
 * #772: offer the popup from an unlocked Home screen.
 *
 * Callers outside Home pass a [WhatsNewSurface] other than
 * [WhatsNewSurface.HOME] and get no dialog. A failure here must not
 * stop unlock, migration, or pairing.
 */
internal object WhatsNew {

    const val ASSET = "whats_new.json"

    fun present(
        fragmentManager: FragmentManager,
        installedVersion: String,
        installKind: InstallKind,
        surface: WhatsNewSurface,
        sessionUnlocked: Boolean,
        blockingDialog: Boolean,
        catalog: WhatsNewCatalog,
        store: WhatsNewStore,
        secureWindow: Boolean,
    ) {
        try {
            if (fragmentManager.findFragmentByTag(WhatsNewDialog.TAG) != null) return
            val notes = catalog.entriesFor(installedVersion)
            val action = decide(
                WhatsNewRequest(
                    installedVersion = installedVersion,
                    seenVersion = store.seenVersion(),
                    installKind = installKind,
                    hasNotes = notes != null,
                    surface = surface,
                    sessionUnlocked = sessionUnlocked,
                    blockingDialog = blockingDialog,
                )
            )
            when (action) {
                WhatsNewAction.DONE, WhatsNewAction.HOLD -> return
                WhatsNewAction.REMEMBER -> store.remember(installedVersion)
                WhatsNewAction.SHOW -> show(
                    fragmentManager,
                    installedVersion,
                    notes.orEmpty(),
                    secureWindow,
                )
            }
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            Timber.w("What's new could not be offered: %s", e.javaClass.simpleName)
        }
    }

    /** Drop the popup when its host leaves the foreground or locks. Does not count as a dismissal. */
    fun dismiss(fragmentManager: FragmentManager) {
        val showing = fragmentManager.findFragmentByTag(WhatsNewDialog.TAG) as? DialogFragment ?: return
        if (!showing.isAdded) return
        try {
            showing.dismissAllowingStateLoss()
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            Timber.w("What's new could not be closed: %s", e.javaClass.simpleName)
        }
    }

    private fun show(
        fragmentManager: FragmentManager,
        installedVersion: String,
        notes: List<String>,
        secureWindow: Boolean,
    ) {
        if (notes.isEmpty() || fragmentManager.isStateSaved) return
        if (fragmentManager.findFragmentByTag(WhatsNewDialog.TAG) != null) return
        val version = normalizeVersion(installedVersion)
        WhatsNewDialog.newInstance(
            version = version,
            entries = notes,
            address = releaseNotesAddress(version),
            secureWindow = secureWindow,
        ).showNow(fragmentManager, WhatsNewDialog.TAG)
    }

    fun catalog(context: Context): WhatsNewCatalog {
        return try {
            context.assets.open(ASSET).bufferedReader().use { reader ->
                WhatsNewCatalog.parse(reader.readText())
            }
        } catch (e: IOException) {
            WhatsNewCatalog.parse("")
        }
    }

    fun secureWindow(displaySecure: Boolean?, hideAsTasks: Boolean?): Boolean =
        screenshotsBlocked(displaySecure, hideAsTasks)
}

internal fun installKindOf(context: Context): InstallKind {
    return try {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        installKind(info.firstInstallTime, info.lastUpdateTime)
    } catch (e: PackageManager.NameNotFoundException) {
        InstallKind.UNKNOWN
    }
}

/** Another dialog or sheet is already up. The notes wait. */
internal fun hasBlockingDialog(fragments: List<androidx.fragment.app.Fragment>): Boolean =
    fragments.any { it is DialogFragment && it.tag != WhatsNewDialog.TAG }
