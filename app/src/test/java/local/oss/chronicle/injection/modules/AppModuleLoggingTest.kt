package local.oss.chronicle.injection.modules

import android.app.Application
import io.mockk.mockk
import okhttp3.logging.HttpLoggingInterceptor
import org.junit.Assert.assertEquals
import org.junit.Test

class AppModuleLoggingTest {
    @Test
    fun `network logging never emits request or response bodies`() {
        val interceptor = AppModule(mockk<Application>(relaxed = true)).loggingInterceptor()

        assertEquals(HttpLoggingInterceptor.Level.NONE, interceptor.level)
    }
}
