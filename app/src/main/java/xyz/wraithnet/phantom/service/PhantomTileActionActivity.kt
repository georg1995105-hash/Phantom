package xyz.wraithnet.phantom.service

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.ContextCompat
import xyz.wraithnet.phantom.MainActivity

/** Non-exported fallback when an OEM disallows FGS dispatch directly from TileService. */
class PhantomTileActionActivity : Activity() {
    private var handled = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handled = savedInstanceState?.getBoolean("handled", false) == true
    }
    override fun onResume() {
        super.onResume()
        if (handled) { finish(); return }
        handled = true
        try {
            if (VpnService.prepare(this) != null) {
                startActivity(Intent(this, MainActivity::class.java)
                    .setAction(PhantomQuickTileService.ACTION_CONNECT_FROM_TILE)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            } else {
                ContextCompat.startForegroundService(this, Intent(this, PhantomVpnService::class.java)
                    .setAction(PhantomVpnService.ACTION_TILE_TOGGLE))
            }
        } catch (_: Exception) {
            Toast.makeText(this, "Откройте Phantom для переключения VPN", Toast.LENGTH_SHORT).show()
        } finally { finish() }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("handled", handled)
        super.onSaveInstanceState(outState)
    }
}
