// Copyright Sierra

package ai.sierra.sdk

/** Marks the native composer API (hideComposer, the composer state callbacks, and image sends). */
@RequiresOptIn(
        message = "The Sierra native composer API is experimental and may change in future releases.",
        level = RequiresOptIn.Level.ERROR
)
@Retention(AnnotationRetention.BINARY)
@Target(
        AnnotationTarget.PROPERTY,
        AnnotationTarget.PROPERTY_GETTER,
        AnnotationTarget.FUNCTION,
        AnnotationTarget.CLASS
)
public annotation class ExperimentalNativeComposerApi
