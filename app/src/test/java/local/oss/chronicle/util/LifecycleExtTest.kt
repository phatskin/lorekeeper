package local.oss.chronicle.util

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.MutableLiveData
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class LifecycleExtTest {
    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    @Test
    fun `DoubleLiveData suppresses equivalent combined values`() {
        val first = MutableLiveData<Int>()
        val second = MutableLiveData<Int>()
        val combined = DoubleLiveData(first, second) { left, right ->
            (left ?: 0) + (right ?: 0)
        }
        val emissions = mutableListOf<Int>()
        combined.observeForever { emissions += it }

        first.value = 1
        second.value = 2
        second.value = 2
        first.value = 1

        assertEquals(listOf(1, 3), emissions)
    }
}
