package com.noop.ui

import android.content.Context

typealias JournalKind = com.noop.domain.JournalKind
typealias JournalGroup = com.noop.domain.JournalGroup
typealias JournalCatalogItem = com.noop.domain.JournalCatalogItem
internal typealias CorruptJournalCatalog = com.noop.domain.CorruptJournalCatalog

fun migrateLegacyJournalCatalog(custom: List<String>, hidden: List<String>): List<JournalCatalogItem> =
    com.noop.domain.migrateLegacyJournalCatalog(custom, hidden)

fun encodeJournalCatalog(items: List<JournalCatalogItem>): String =
    com.noop.domain.encodeJournalCatalog(items)

fun decodeJournalCatalog(json: String): List<JournalCatalogItem> =
    com.noop.domain.decodeJournalCatalog(json)

fun loadJournalCatalogItems(context: Context): List<JournalCatalogItem> =
    com.noop.domain.loadJournalCatalogItems(context)

internal fun loadStrictJournalCatalogItems(context: Context): List<JournalCatalogItem> =
    com.noop.domain.loadStrictJournalCatalogItems(context)

fun saveJournalCatalogItems(context: Context, items: List<JournalCatalogItem>) =
    com.noop.domain.saveJournalCatalogItems(context, items)
