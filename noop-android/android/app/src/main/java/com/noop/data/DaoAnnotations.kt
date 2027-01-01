package com.noop.data

/** Source metadata for the persisted entity shapes shared with existing archives. */
@Retention(AnnotationRetention.SOURCE) @Target(AnnotationTarget.CLASS)
annotation class Entity(
    val tableName: String = "",
    val primaryKeys: Array<String> = [],
    val indices: Array<Index> = [],
)

@Retention(AnnotationRetention.SOURCE)
annotation class Index(val value: Array<String> = [], val name: String = "", val unique: Boolean = false)

@Retention(AnnotationRetention.SOURCE) @Target(AnnotationTarget.FIELD, AnnotationTarget.VALUE_PARAMETER, AnnotationTarget.PROPERTY)
annotation class PrimaryKey(val autoGenerate: Boolean = false)

@Retention(AnnotationRetention.SOURCE) @Target(AnnotationTarget.FIELD, AnnotationTarget.VALUE_PARAMETER, AnnotationTarget.PROPERTY)
annotation class ColumnInfo(val name: String = "", val defaultValue: String = "")
