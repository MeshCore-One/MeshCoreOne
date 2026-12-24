package one.meshcore.testing.fixtures

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking

fun CoroutineScope.cancelAndJoinBlocking() {
    val job = coroutineContext.job
    runBlocking { job.cancelAndJoin() }
}
