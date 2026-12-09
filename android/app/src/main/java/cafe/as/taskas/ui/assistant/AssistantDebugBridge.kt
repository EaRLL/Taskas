package cafe.`as`.taskas.ui.assistant

/**
 * Мост только для debug-сборки: позволяет влить текстовую команду в открытый
 * оверлей через broadcast, не используя микрофон. В release-сборке receiver
 * отсутствует (он объявлен в src/debug/AndroidManifest.xml), поэтому мост
 * ни на что не влияет.
 */
object AssistantDebugBridge {
    @Volatile
    var overlay: AssistantOverlay? = null
}
