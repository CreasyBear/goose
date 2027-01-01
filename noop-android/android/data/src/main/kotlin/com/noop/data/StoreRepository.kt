package com.noop.data

import com.noop.core.CoreStoreError
import com.noop.core.DismissDetectedRequest
import com.noop.core.DismissalReceipt
import com.noop.core.DistinctQuestionsRequest
import com.noop.core.DistinctQuestionsReply
import com.noop.core.Result
import com.noop.core.StorePort
import com.noop.core.SupplyPort

/** Application composition only. Neither port is on a renderer's compile classpath. */
interface StoreAccess {
    val port: StorePort
    val supply: SupplyPort
    suspend fun distinctQuestions(request: DistinctQuestionsRequest): Result<DistinctQuestionsReply, CoreStoreError>
    suspend fun dismissDetected(request: DismissDetectedRequest): Result<DismissalReceipt, CoreStoreError>
}

object StoreBindings {
    fun open(port: StorePort = StorePort, supply: SupplyPort = SupplyPort.Default): StoreAccess =
        StoreRepository(port, supply)
}

internal class StoreRepository(
    override val port: StorePort,
    override val supply: SupplyPort,
) : StoreAccess {
    override suspend fun distinctQuestions(request: DistinctQuestionsRequest): Result<DistinctQuestionsReply, CoreStoreError> {
        if (request.devices.isEmpty()) return Result.Ok(DistinctQuestionsReply(emptyList()))
        if (request.devices.any { it.value.isBlank() }) return Result.Err(CoreStoreError.Invalid)
        return port.distinctQuestions(request)
    }

    override suspend fun dismissDetected(request: DismissDetectedRequest): Result<DismissalReceipt, CoreStoreError> {
        if (request.deviceId.value.isBlank() || request.sport.isBlank() || request.startTs.value < 0 ||
            request.dismissedAt.value < request.startTs.value
        ) {
            return Result.Err(CoreStoreError.Invalid)
        }
        // The caller may retry a failed read. A write with an unknown commit must never be replayed here.
        return port.dismissDetected(request)
    }
}
