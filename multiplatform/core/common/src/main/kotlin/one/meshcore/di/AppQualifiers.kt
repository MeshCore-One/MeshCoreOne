package one.meshcore.di

import dev.zacsweers.metro.Qualifier
import one.meshcore.model.Uuid

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class AppCoroutineScope

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class IoDispatcher

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class MainDispatcher

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class DefaultDispatcher

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ConnectionDispatcher

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ConnectionCoroutineScope

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class DataStoreScope

interface AppClock {
    fun nowEpochMillis(): Long
    fun nowEpochSeconds(): Double = nowEpochMillis() / MILLIS_PER_SECOND
    fun newUuid(): Uuid = Uuid.random()

    private companion object {
        const val MILLIS_PER_SECOND = 1000.0
    }
}
