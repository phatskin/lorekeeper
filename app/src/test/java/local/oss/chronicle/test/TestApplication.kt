package local.oss.chronicle.test

import android.app.Application

/** Lightweight JVM-test application; production DI and process startup are not part of unit tests. */
class TestApplication : Application()
