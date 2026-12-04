package io.github.immichmediapicker.local

import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class MediaIndexFailureTest {
    @Test
    fun `recorded missing primary volume requests a retry and retains its cause`() {
        val failure = IllegalArgumentException("Volume external_primary not found")
        val retry = assertThrows(MediaIndexRetryException::class.java) {
            rethrowMediaIndexFailure(failure)
        }
        assertSame(failure, retry.cause)
    }

    @Test
    fun `temporarily detached removable volume also requests a retry`() {
        val failure = IllegalArgumentException("Volume 1234-5678 currently unavailable")
        val retry = assertThrows(MediaIndexRetryException::class.java) {
            rethrowMediaIndexFailure(failure)
        }
        assertSame(failure, retry.cause)
    }

    @Test
    fun `a malformed projection is not disguised as unavailable storage`() {
        val failure = IllegalArgumentException("column missing does not exist")
        val propagated = assertThrows(IllegalArgumentException::class.java) {
            rethrowMediaIndexFailure(failure)
        }
        assertSame(failure, propagated)
    }

    @Test
    fun `an exception without a message is preserved`() {
        val failure = IllegalArgumentException()
        val propagated = assertThrows(IllegalArgumentException::class.java) {
            rethrowMediaIndexFailure(failure)
        }
        assertSame(failure, propagated)
    }
}
