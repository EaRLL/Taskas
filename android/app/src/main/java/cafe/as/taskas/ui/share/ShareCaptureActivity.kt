package cafe.`as`.taskas.ui.share

import com.journeyapps.barcodescanner.CaptureActivity

/**
 * Ориентация QR-сканера задаётся в манифесте (`sensor`).
 *
 * Штатная CaptureActivity из zxing-android-embedded объявлена в библиотеке
 * как `sensorLandscape`, поэтому даже при `setOrientationLocked(false)`
 * камера открывалась горизонтально на вертикальном экране. Собственная
 * Activity с той же реализацией, но `screenOrientation="sensor"`, следует
 * текущей ориентации устройства.
 */
class ShareCaptureActivity : CaptureActivity()
