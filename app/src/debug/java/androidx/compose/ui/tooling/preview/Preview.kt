package androidx.compose.ui.tooling.preview

// Debug-only marker for the preview entry points while the app has no Compose tooling dependency.
// Remove this declaration when the official ui-tooling-preview artifact is added.
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.ANNOTATION_CLASS)
internal annotation class Preview(
    val showBackground: Boolean = false,
    val widthDp: Int = -1,
    val heightDp: Int = -1,
)
