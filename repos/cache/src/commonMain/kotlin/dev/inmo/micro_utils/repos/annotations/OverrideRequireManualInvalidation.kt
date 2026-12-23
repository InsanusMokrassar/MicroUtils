package dev.inmo.micro_utils.repos.annotations


/**
 * Marks an invalidation hook whose override must arrange its own initial refresh once the
 * subclass state needed for loading is ready.
 */
@RequiresOptIn(
    "Overriding of this invalidate message requires manual launching of invalidation on class initialization process",
    RequiresOptIn.Level.WARNING
)
@Target(
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.FIELD,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.FUNCTION,
)
annotation class OverrideRequireManualInvalidation