package com.noop.data

import com.noop.core.CoreHydratedStore
import com.noop.core.CoreStoreError
import com.noop.core.HrNightBuckets
import com.noop.core.Result as CoreResult

internal suspend fun readNightBuckets(
    deviceId: String, windows: List<LongRange>, bucketSeconds: Long,
): CoreResult<List<List<HrBucket>>, CoreStoreError> =
    HrNightBuckets.read(deviceId, windows, bucketSeconds).map { nights ->
        nights.map { rows -> rows.map { HrBucket(it.bucket, it.avgBpm, it.minBpm, it.maxBpm) } }
    }

/** The DAO can retry through its individual window queries. Trends requires the complete batch. */
internal suspend fun CoreHydratedStore.hrBucketsForNights(
    deviceId: String, windows: List<LongRange>, bucketSeconds: Long = 900,
): List<List<HrBucket>>? = readNightBuckets(deviceId, windows, bucketSeconds).getOrNull()
