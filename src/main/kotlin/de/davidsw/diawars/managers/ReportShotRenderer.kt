package de.davidsw.diawars.managers

import org.bukkit.entity.Player
import org.bukkit.map.MapCanvas
import org.bukkit.map.MapRenderer
import org.bukkit.map.MapView
import java.awt.image.BufferedImage

/**
 * Paints a screenshot attachment (player report or bug report) onto a map
 * (admin review handout via {@code /admin report shot <id>} /
 * {@code /admin bug shot <id>}).
 *
 * Like [ImageMapRenderer] it paints exactly once per server session: the
 * pixels persist in the map data afterwards. Shot maps are deliberately
 * NOT tracked in ImageMapStore — they are not player images, so they must
 * never surface in image browsing, adoption or the vanilla restore path.
 * The [imageLoader] supplies the decoded 128x128 preview (null = no paint).
 */
class ReportShotRenderer(
    private val imageLoader: () -> BufferedImage?,
) : MapRenderer() {
    @Volatile
    private var done = false

    override fun render(view: MapView, canvas: MapCanvas, player: Player) {
        if (done) return
        done = true
        val image = imageLoader() ?: return
        canvas.drawImage(0, 0, image)
    }
}
