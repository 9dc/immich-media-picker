package io.github.immichmediapicker.local

/**
 * Purpose: distinguish a temporarily unavailable MediaStore from a malformed query.
 * Invocation: queryCollection translates the exception received through ContentResolver.
 * Contract: preserve the cause; unrelated IllegalArgumentExceptions must still be reported.
 * Verification: MediaIndexFailureTest covers the recorded volume error and unrelated failures.
 */
internal fun rethrowMediaIndexFailure(error: IllegalArgumentException): Nothing {
    val message = error.message.orEmpty()
    if (message.startsWith("Volume ") &&
        (message.endsWith(" not found") || message.endsWith(" currently unavailable"))
    ) {
        throw MediaIndexRetryException(message, error)
    }
    throw error
}

/** A job retry, rather than a successful empty or partially built local-media snapshot. */
internal class MediaIndexRetryException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)
