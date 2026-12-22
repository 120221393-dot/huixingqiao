package com.gggateway.app

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

internal object BridgeIcons {
    val Copy = outline("Copy") {
        moveTo(8f, 8f)
        lineTo(20f, 8f)
        lineTo(20f, 21f)
        lineTo(8f, 21f)
        close()
        moveTo(4f, 16f)
        lineTo(4f, 3f)
        lineTo(16f, 3f)
    }

    val Export = outline("Export") {
        moveTo(12f, 4f)
        lineTo(12f, 15f)
        moveTo(8f, 8f)
        lineTo(12f, 4f)
        lineTo(16f, 8f)
        moveTo(4f, 15f)
        lineTo(4f, 19f)
        lineTo(20f, 19f)
        lineTo(20f, 15f)
    }

    val Stop = ImageVector.Builder(name = "Stop", defaultWidth = 24.dp, defaultHeight = 24.dp,
        viewportWidth = 24f, viewportHeight = 24f).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(6f, 6f)
            lineTo(18f, 6f)
            lineTo(18f, 18f)
            lineTo(6f, 18f)
            close()
        }
    }.build()

    val Bolt = outline("Bolt") {
        moveTo(13f, 2f)
        lineTo(4f, 14f)
        lineTo(11f, 14f)
        lineTo(10f, 22f)
        lineTo(20f, 10f)
        lineTo(13f, 10f)
        close()
    }

    val Minus = outline("Minus") {
        moveTo(5f, 12f)
        lineTo(19f, 12f)
    }

    val Filter = outline("Filter") {
        moveTo(4f, 6.5f)
        lineTo(20f, 6.5f)
        moveTo(7f, 12f)
        lineTo(17f, 12f)
        moveTo(10f, 17.5f)
        lineTo(14f, 17.5f)
    }

    val Clock = outline("Clock") {
        circle()
        moveTo(12f, 7f)
        lineTo(12f, 12f)
        lineTo(15.5f, 14f)
    }

    val PauseCircle = outline("PauseCircle") {
        circle()
        moveTo(10f, 8.5f)
        lineTo(10f, 15.5f)
        moveTo(14f, 8.5f)
        lineTo(14f, 15.5f)
    }

    val AlertCircle = outline("AlertCircle") {
        circle()
        moveTo(12f, 7.5f)
        lineTo(12f, 12.5f)
        moveTo(12f, 16f)
        lineTo(12f, 16.2f)
    }

    val Processor = outline("Processor") {
        moveTo(5.5f, 5.5f)
        lineTo(18.5f, 5.5f)
        lineTo(18.5f, 18.5f)
        lineTo(5.5f, 18.5f)
        close()
        moveTo(9.5f, 9.5f)
        lineTo(14.5f, 9.5f)
        lineTo(14.5f, 14.5f)
        lineTo(9.5f, 14.5f)
        close()
        for (pin in listOf(8f, 12f, 16f)) {
            moveTo(pin, 2.5f)
            lineTo(pin, 5.5f)
            moveTo(pin, 18.5f)
            lineTo(pin, 21.5f)
            moveTo(2.5f, pin)
            lineTo(5.5f, pin)
            moveTo(18.5f, pin)
            lineTo(21.5f, pin)
        }
    }

    val Inbox = outline("Inbox") {
        moveTo(3f, 12f)
        lineTo(6.5f, 5f)
        lineTo(17.5f, 5f)
        lineTo(21f, 12f)
        lineTo(21f, 19f)
        lineTo(3f, 19f)
        close()
        moveTo(3f, 12f)
        lineTo(8.5f, 12f)
        lineTo(10f, 15f)
        lineTo(14f, 15f)
        lineTo(15.5f, 12f)
        lineTo(21f, 12f)
    }

    val Priority = outline("Priority") {
        moveTo(12f, 3f)
        lineTo(12f, 16f)
        moveTo(7f, 11f)
        lineTo(12f, 16f)
        lineTo(17f, 11f)
        moveTo(4f, 21f)
        lineTo(20f, 21f)
    }

    val Sun = outline("Sun") {
        moveTo(16.5f, 12f)
        arcTo(4.5f, 4.5f, 0f, false, true, 7.5f, 12f)
        arcTo(4.5f, 4.5f, 0f, false, true, 16.5f, 12f)
        close()
        moveTo(12f, 2f)
        lineTo(12f, 4f)
        moveTo(12f, 20f)
        lineTo(12f, 22f)
        moveTo(2f, 12f)
        lineTo(4f, 12f)
        moveTo(20f, 12f)
        lineTo(22f, 12f)
        moveTo(5f, 5f)
        lineTo(6.5f, 6.5f)
        moveTo(17.5f, 17.5f)
        lineTo(19f, 19f)
        moveTo(5f, 19f)
        lineTo(6.5f, 17.5f)
        moveTo(17.5f, 6.5f)
        lineTo(19f, 5f)
    }

    val Moon = outline("Moon") {
        moveTo(20.5f, 14f)
        curveTo(18.9f, 19.2f, 13.2f, 21.9f, 8.4f, 19.7f)
        curveTo(3.6f, 17.6f, 2.1f, 12f, 4.7f, 7.7f)
        curveTo(6.1f, 5.4f, 8.4f, 4.1f, 11f, 3.7f)
        curveTo(7.9f, 9.5f, 13.5f, 16.1f, 20.5f, 14f)
        close()
    }

    val Phone = outline("Phone") {
        moveTo(8f, 2.5f)
        lineTo(16f, 2.5f)
        curveTo(17.1f, 2.5f, 18f, 3.4f, 18f, 4.5f)
        lineTo(18f, 19.5f)
        curveTo(18f, 20.6f, 17.1f, 21.5f, 16f, 21.5f)
        lineTo(8f, 21.5f)
        curveTo(6.9f, 21.5f, 6f, 20.6f, 6f, 19.5f)
        lineTo(6f, 4.5f)
        curveTo(6f, 3.4f, 6.9f, 2.5f, 8f, 2.5f)
        close()
        moveTo(11f, 18.5f)
        lineTo(13f, 18.5f)
    }

    val Globe = outline("Globe") {
        moveTo(21f, 12f)
        arcTo(9f, 9f, 0f, false, true, 3f, 12f)
        arcTo(9f, 9f, 0f, false, true, 21f, 12f)
        close()
        moveTo(3f, 12f)
        lineTo(21f, 12f)
        moveTo(12f, 3f)
        curveTo(7.4f, 7.8f, 7.4f, 16.2f, 12f, 21f)
        curveTo(16.6f, 16.2f, 16.6f, 7.8f, 12f, 3f)
    }

    val Browser = outline("Browser") {
        moveTo(5f, 4f)
        lineTo(19f, 4f)
        curveTo(20.1f, 4f, 21f, 4.9f, 21f, 6f)
        lineTo(21f, 18f)
        curveTo(21f, 19.1f, 20.1f, 20f, 19f, 20f)
        lineTo(5f, 20f)
        curveTo(3.9f, 20f, 3f, 19.1f, 3f, 18f)
        lineTo(3f, 6f)
        curveTo(3f, 4.9f, 3.9f, 4f, 5f, 4f)
        close()
        moveTo(3f, 8.5f)
        lineTo(21f, 8.5f)
    }

    val Import = outline("Import") {
        moveTo(12f, 3f)
        lineTo(12f, 15f)
        moveTo(8f, 11f)
        lineTo(12f, 15f)
        lineTo(16f, 11f)
        moveTo(4f, 15f)
        lineTo(4f, 19f)
        curveTo(4f, 20.1f, 4.9f, 21f, 6f, 21f)
        lineTo(18f, 21f)
        curveTo(19.1f, 21f, 20f, 20.1f, 20f, 19f)
        lineTo(20f, 15f)
    }

    val Visible = outline("Visible") {
        moveTo(2f, 12f)
        curveTo(4.4f, 7.5f, 7.9f, 5.5f, 12f, 5.5f)
        curveTo(16.1f, 5.5f, 19.6f, 7.5f, 22f, 12f)
        curveTo(19.6f, 16.5f, 16.1f, 18.5f, 12f, 18.5f)
        curveTo(7.9f, 18.5f, 4.4f, 16.5f, 2f, 12f)
        close()
        moveTo(15f, 12f)
        curveTo(15f, 10.34f, 13.66f, 9f, 12f, 9f)
        curveTo(10.34f, 9f, 9f, 10.34f, 9f, 12f)
        curveTo(9f, 13.66f, 10.34f, 15f, 12f, 15f)
        curveTo(13.66f, 15f, 15f, 13.66f, 15f, 12f)
        close()
    }

    val Hidden = outline("Hidden") {
        moveTo(3f, 3f)
        lineTo(21f, 21f)
        moveTo(5.5f, 8.3f)
        curveTo(4f, 9.3f, 3f, 10.6f, 2f, 12f)
        curveTo(4.4f, 16.5f, 7.9f, 18.5f, 12f, 18.5f)
        curveTo(13.8f, 18.5f, 15.3f, 18.1f, 16.7f, 17.5f)
        moveTo(8.5f, 6.1f)
        curveTo(9.6f, 5.7f, 10.8f, 5.5f, 12f, 5.5f)
        curveTo(16.1f, 5.5f, 19.6f, 7.5f, 22f, 12f)
        curveTo(21.1f, 13.7f, 20.1f, 14.9f, 18.8f, 16f)
    }

    val Server = outline("Server") {
        moveTo(4f, 5.5f)
        curveTo(4f, 4.4f, 4.9f, 3.5f, 6f, 3.5f)
        lineTo(18f, 3.5f)
        curveTo(19.1f, 3.5f, 20f, 4.4f, 20f, 5.5f)
        lineTo(20f, 9.5f)
        curveTo(20f, 10.6f, 19.1f, 11.5f, 18f, 11.5f)
        lineTo(6f, 11.5f)
        curveTo(4.9f, 11.5f, 4f, 10.6f, 4f, 9.5f)
        close()
        moveTo(4f, 14.5f)
        curveTo(4f, 13.4f, 4.9f, 12.5f, 6f, 12.5f)
        lineTo(18f, 12.5f)
        curveTo(19.1f, 12.5f, 20f, 13.4f, 20f, 14.5f)
        lineTo(20f, 18.5f)
        curveTo(20f, 19.6f, 19.1f, 20.5f, 18f, 20.5f)
        lineTo(6f, 20.5f)
        curveTo(4.9f, 20.5f, 4f, 19.6f, 4f, 18.5f)
        close()
        moveTo(7.5f, 7.5f)
        lineTo(7.6f, 7.5f)
        moveTo(7.5f, 16.5f)
        lineTo(7.6f, 16.5f)
    }

    val Chart = outline("Chart") {
        moveTo(4f, 20f)
        lineTo(20f, 20f)
        moveTo(7f, 20f)
        lineTo(7f, 13f)
        moveTo(12f, 20f)
        lineTo(12f, 6f)
        moveTo(17f, 20f)
        lineTo(17f, 10f)
    }

    val ListDoc = outline("ListDoc") {
        moveTo(5f, 4f)
        lineTo(19f, 4f)
        curveTo(20.1f, 4f, 21f, 4.9f, 21f, 6f)
        lineTo(21f, 18f)
        curveTo(21f, 19.1f, 20.1f, 20f, 19f, 20f)
        lineTo(5f, 20f)
        curveTo(3.9f, 20f, 3f, 19.1f, 3f, 18f)
        lineTo(3f, 6f)
        curveTo(3f, 4.9f, 3.9f, 4f, 5f, 4f)
        close()
        moveTo(7.5f, 9f)
        lineTo(16.5f, 9f)
        moveTo(7.5f, 12.5f)
        lineTo(16.5f, 12.5f)
        moveTo(7.5f, 16f)
        lineTo(13f, 16f)
    }

    val Terminal = outline("Terminal") {
        moveTo(5f, 4.5f)
        lineTo(19f, 4.5f)
        curveTo(20.1f, 4.5f, 21f, 5.4f, 21f, 6.5f)
        lineTo(21f, 17.5f)
        curveTo(21f, 18.6f, 20.1f, 19.5f, 19f, 19.5f)
        lineTo(5f, 19.5f)
        curveTo(3.9f, 19.5f, 3f, 18.6f, 3f, 17.5f)
        lineTo(3f, 6.5f)
        curveTo(3f, 5.4f, 3.9f, 4.5f, 5f, 4.5f)
        close()
        moveTo(7.5f, 9.5f)
        lineTo(10.5f, 12f)
        lineTo(7.5f, 14.5f)
        moveTo(12.5f, 14.5f)
        lineTo(16.5f, 14.5f)
    }

    val Swap = outline("Swap") {
        moveTo(4f, 8.5f)
        lineTo(20f, 8.5f)
        moveTo(16f, 4.5f)
        lineTo(20f, 8.5f)
        lineTo(16f, 12.5f)
        moveTo(20f, 15.5f)
        lineTo(4f, 15.5f)
        moveTo(8f, 11.5f)
        lineTo(4f, 15.5f)
        lineTo(8f, 19.5f)
    }

    val Palette = outline("Palette") {
        moveTo(12f, 3f)
        curveTo(7f, 3f, 3f, 7f, 3f, 12f)
        curveTo(3f, 17f, 7f, 21f, 12f, 21f)
        curveTo(13.6f, 21f, 14.8f, 19.9f, 14.8f, 18.5f)
        curveTo(14.8f, 17.8f, 14.5f, 17.2f, 14.1f, 16.7f)
        curveTo(13.8f, 16.3f, 13.7f, 15.9f, 13.7f, 15.5f)
        curveTo(13.7f, 14.6f, 14.4f, 14f, 15.3f, 14f)
        lineTo(17.2f, 14f)
        curveTo(19.3f, 14f, 21f, 12.3f, 21f, 10.2f)
        curveTo(21f, 6.2f, 17f, 3f, 12f, 3f)
        close()
        moveTo(7.5f, 11f)
        lineTo(7.6f, 11f)
        moveTo(10f, 7.5f)
        lineTo(10.1f, 7.5f)
        moveTo(14.5f, 7.5f)
        lineTo(14.6f, 7.5f)
        moveTo(16.8f, 10.2f)
        lineTo(16.9f, 10.2f)
    }

    val InfoCircle = outline("InfoCircle") {
        circle()
        moveTo(12f, 11f)
        lineTo(12f, 16f)
        moveTo(12f, 8f)
        lineTo(12f, 8.2f)
    }

    val Vertex = outline("Vertex") {
        moveTo(12f, 2.5f)
        lineTo(20.5f, 7f)
        lineTo(20.5f, 17f)
        lineTo(12f, 21.5f)
        lineTo(3.5f, 17f)
        lineTo(3.5f, 7f)
        close()
        moveTo(12f, 12f)
        lineTo(17f, 9f)
        moveTo(12f, 12f)
        lineTo(7f, 9f)
        moveTo(12f, 12f)
        lineTo(12f, 17.5f)
    }

    val Key = outline("Key") {
        moveTo(15.5f, 4f)
        arcTo(3.5f, 3.5f, 0f, false, true, 15.5f, 11f)
        arcTo(3.5f, 3.5f, 0f, false, true, 15.5f, 4f)
        moveTo(12f, 11f)
        lineTo(9f, 14f)
        lineTo(6.5f, 14f)
        lineTo(5f, 15.5f)
        lineTo(5f, 17.5f)
        moveTo(7f, 17.5f)
        lineTo(9f, 19.5f)
        lineTo(11f, 17.5f)
        moveTo(9f, 14f)
        lineTo(9f, 19.5f)
    }

    val GitHub = ImageVector.Builder(
        name = "GitHub",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(12.000f, 0.297f)
            curveTo(5.370f, 0.297f, 0.000f, 5.670f, 0.000f, 12.297f)
            curveTo(0.000f, 17.600f, 3.438f, 22.097f, 8.205f, 23.682f)
            curveTo(8.805f, 23.795f, 9.025f, 23.424f, 9.025f, 23.105f)
            curveTo(9.025f, 22.820f, 9.015f, 22.065f, 9.010f, 21.065f)
            curveTo(5.672f, 21.789f, 4.968f, 19.455f, 4.968f, 19.455f)
            curveTo(4.422f, 18.070f, 3.633f, 17.700f, 3.633f, 17.700f)
            curveTo(2.546f, 16.956f, 3.717f, 16.971f, 3.717f, 16.971f)
            curveTo(4.922f, 17.055f, 5.555f, 18.207f, 5.555f, 18.207f)
            curveTo(6.625f, 20.042f, 8.364f, 19.512f, 9.050f, 19.205f)
            curveTo(9.158f, 18.429f, 9.467f, 17.900f, 9.810f, 17.600f)
            curveTo(7.145f, 17.300f, 4.344f, 16.268f, 4.344f, 11.670f)
            curveTo(4.344f, 10.360f, 4.809f, 9.290f, 5.579f, 8.450f)
            curveTo(5.444f, 8.147f, 5.039f, 6.927f, 5.684f, 5.274f)
            curveTo(5.684f, 5.274f, 6.689f, 4.952f, 8.984f, 6.504f)
            curveTo(9.944f, 6.237f, 10.964f, 6.105f, 11.984f, 6.099f)
            curveTo(13.004f, 6.105f, 14.024f, 6.237f, 14.984f, 6.504f)
            curveTo(17.264f, 4.952f, 18.269f, 5.274f, 18.269f, 5.274f)
            curveTo(18.914f, 6.927f, 18.509f, 8.147f, 18.389f, 8.450f)
            curveTo(19.154f, 9.290f, 19.619f, 10.360f, 19.619f, 11.670f)
            curveTo(19.619f, 16.280f, 16.814f, 17.295f, 14.144f, 17.590f)
            curveTo(14.564f, 17.950f, 14.954f, 18.686f, 14.954f, 19.810f)
            curveTo(14.954f, 21.416f, 14.939f, 22.706f, 14.939f, 23.096f)
            curveTo(14.939f, 23.411f, 15.149f, 23.786f, 15.764f, 23.666f)
            curveTo(20.565f, 22.092f, 24.000f, 17.592f, 24.000f, 12.297f)
            curveTo(24.000f, 5.670f, 18.627f, 0.297f, 12.000f, 0.297f)
            close()
        }
    }.build()

    private fun PathBuilder.circle() {
        moveTo(21f, 12f)
        arcTo(9f, 9f, 0f, false, true, 3f, 12f)
        arcTo(9f, 9f, 0f, false, true, 21f, 12f)
        close()
    }

    private fun outline(name: String, draw: PathBuilder.() -> Unit) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .apply { path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round, pathBuilder = draw) }.build()
}
