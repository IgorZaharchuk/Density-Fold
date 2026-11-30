package com.densityfold.backend.root

import android.content.Context
import com.rootcore.RootCore
import com.rootcore.RootCoreArguments
import com.rootcore.RootCorePolicy
import com.rootcore.RootCoreSession
import com.rootcore.RootObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Runs in the RootCore process with UID 0.
 * CREATE_OBJECT and INVOKE_METHOD execute trusted app code as root.
 */
class RootDensityOperations {
    fun readDensity(displayId: Int): Int =
        WindowManagerDensity.get(displayId)

    fun writeDensity(displayId: Int, dpi: Int): Int =
        WindowManagerDensity.set(displayId, dpi)
}

object RootCommandRunner {
    private const val CONNECT_TIMEOUT_MS = 20_000L

    private val mutex = Mutex()

    @Volatile
    private var appContext: Context? = null

    private var session: RootCoreSession? = null
    private var operations: RootObject<RootDensityOperations>? = null

    private val policy: RootCorePolicy by lazy {
        RootCorePolicy.denyAll()
            .allowCreateObject()
            .allowInvokeMethod()
            .allowReleaseObject()
            .build()
    }

    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    private fun closeLocked() {
        val oldObject = operations
        val oldSession = session
        operations = null
        session = null

        try {
            oldObject?.close()
        } catch (_: Exception) {
        }

        try {
            oldSession?.close()
        } catch (_: Exception) {
        }
    }

    private fun ensureSessionLocked():
        Pair<RootCoreSession, RootObject<RootDensityOperations>> {
        val activeSession = session
        val activeObject = operations

        if (activeSession != null && activeObject != null &&
            activeSession.isConnected() && !activeObject.isClosed()
        ) {
            return activeSession to activeObject
        }

        closeLocked()

        val context = appContext
            ?: throw IllegalStateException("RootCommandRunner не инициализирован")

        val opened = RootCore.open(context, policy, CONNECT_TIMEOUT_MS)
        var remoteObject: RootObject<RootDensityOperations>? = null

        try {
            remoteObject = opened.createObject(RootDensityOperations::class.java)

            val uid = opened.ping()
            if (uid != 0) {
                throw SecurityException("RootCore вернул UID $uid вместо UID 0")
            }

            session = opened
            operations = remoteObject
            return opened to remoteObject
        } catch (error: Exception) {
            try {
                remoteObject?.close()
            } catch (_: Exception) {
            }
            try {
                opened.close()
            } catch (_: Exception) {
            }
            throw error
        }
    }

    private suspend fun <T> withRemote(
        block: (RootCoreSession, RootObject<RootDensityOperations>) -> T
    ): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            val (activeSession, remoteObject) = ensureSessionLocked()

            try {
                block(activeSession, remoteObject)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                closeLocked()
                throw error
            }
        }
    }

    suspend fun getProcessUid(): Int =
        withRemote { activeSession, _ -> activeSession.ping() }

    suspend fun getCurrentDensity(): Result<Int> {
        return try {
            val density = withRemote { _, remote ->
                val args = RootCoreArguments.builder()
                    .add(Int::class.javaPrimitiveType!!, 0)
                    .build()

                remote.invoke("readDensity", Int::class.javaObjectType, args)
            }

            if (density <= 0) {
                throw IllegalStateException(
                    "WindowManager вернул недопустимую плотность: $density"
                )
            }
            Result.success(density)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    suspend fun setDensity(dpi: Int): Result<Int> {
        if (dpi !in 1..10000) {
            return Result.failure(
                IllegalArgumentException("Недопустимое значение DPI: $dpi")
            )
        }

        return try {
            val actual = withRemote { _, remote ->
                val args = RootCoreArguments.builder()
                    .add(Int::class.javaPrimitiveType!!, 0)
                    .add(Int::class.javaPrimitiveType!!, dpi)
                    .build()

                remote.invoke("writeDensity", Int::class.javaObjectType, args)
            }
            Result.success(actual)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    suspend fun closeSession() {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                closeLocked()
            }
        }
    }
}
