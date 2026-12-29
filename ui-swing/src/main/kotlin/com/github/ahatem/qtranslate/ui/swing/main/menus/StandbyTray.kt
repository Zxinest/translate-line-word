package com.github.ahatem.qtranslate.ui.swing.main.menus

import com.github.ahatem.qtranslate.core.localization.LocalizationManager
import kotlinx.coroutines.CompletableDeferred
import java.awt.Color
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.JDialog
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener

internal fun showTrayPopup(menu: JPopupMenu, event: MouseEvent) {
    val owner = JDialog().apply {
        isUndecorated = true
        isAlwaysOnTop = true
        setSize(1, 1)
        setLocation(event.xOnScreen, event.yOnScreen)
        addWindowFocusListener(object : WindowAdapter() {
            override fun windowLostFocus(e: WindowEvent) {
                if (e.oppositeWindow?.owner !== this@apply) menu.isVisible = false
            }
        })
        isVisible = true
    }
    // Disposing the owner immediately can take the menu down with it on Windows.
    menu.addPopupMenuListener(object : PopupMenuListener {
        override fun popupMenuWillBecomeVisible(e: PopupMenuEvent) = Unit
        override fun popupMenuCanceled(e: PopupMenuEvent) = Unit
        override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent) {
            SwingUtilities.invokeLater { owner.dispose() }
        }
    })
    try {
        menu.show(owner, 0, -menu.preferredSize.height)
    } catch (error: RuntimeException) {
        owner.dispose()
        throw error
    }
}

/** Takes over the existing icon without keeping the disposed frame's listeners alive. */
class StandbyTray internal constructor(private val icon: TrayIcon, localizer: LocalizationManager) {
    enum class Action { RESUME, EXIT }

    private val decision = CompletableDeferred<Action>()
    private val resume = localizer.getString("system_tray_menu.resume")
    private val exit = localizer.getString("system_tray_menu.exit")

    init {
        icon.mouseListeners.forEach(icon::removeMouseListener)
        icon.toolTip = "QTranslate · " + localizer.getString("system_tray_menu.paused")
        icon.image = BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB).apply {
            val g = createGraphics()
            g.color = Color(0x436176)
            g.fillRoundRect(0, 0, 32, 32, 10, 10)
            g.color = Color.WHITE
            g.fillRect(8, 7, 6, 18)
            g.fillRect(18, 7, 6, 18)
            g.dispose()
        }
        icon.addMouseListener(object : MouseAdapter() {
            override fun mouseReleased(e: MouseEvent) {
                if (e.isPopupTrigger && !decision.isCompleted) showTrayPopup(menu(), e)
            }
        })
    }

    internal fun menu() = StandbyTrayMenu(resume, exit,
        onResume = { decision.complete(Action.RESUME) },
        onExit = { decision.complete(Action.EXIT) }
    )

    suspend fun awaitAction(): Action = decision.await()

    fun remove() {
        SystemTray.getSystemTray().remove(icon)
    }
}
