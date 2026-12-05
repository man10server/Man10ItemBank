package red.man10.man10itembank.service

import java.util.UUID

/*
 * Man10MarketService の API でやり取りする本文の形。
 * 項目名は API の JSON と同じにしてある(Man10MarketService の docs/API.md を参照)。
 * 値が null の項目は、送る時に省かれる。
 */

////////////////////////////////
//      要求
////////////////////////////////

/** 操作したプレイヤーがいた場所。倉庫の台帳に残る */
data class LocationBody(val world: String, val x: Double, val y: Double, val z: Double)

/**
 * 倉庫の在庫の変更(add / take / set)。
 *
 * @param orderUuid 操作したプレイヤー。コンソールからの操作では orderPlayerName と共に null
 * @param uuid 倉庫の持ち主
 * @param action 台帳に残す操作の種類。set では null
 */
data class StorageChangeBody(
    val requestId: UUID,
    val orderUuid: UUID?,
    val orderPlayerName: String?,
    val uuid: UUID,
    val playerName: String,
    val itemId: Int,
    val amount: Int,
    val action: String?,
    val location: LocationBody?,
)

/** 別のプレイヤーへの譲渡 */
data class StorageTransferBody(
    val requestId: UUID,
    val orderUuid: UUID?,
    val orderPlayerName: String?,
    val fromUuid: UUID,
    val fromPlayerName: String,
    val toUuid: UUID,
    val toPlayerName: String,
    val itemId: Int,
    val amount: Int,
    val location: LocationBody?,
)

/** 複数のプレイヤー・複数の銘柄の在庫を、まとめて増やす。entries は 2,000 件まで */
data class StorageBatchBody(
    val requestId: UUID,
    val action: String,
    val entries: List<StorageBatchEntryBody>,
)

data class StorageBatchEntryBody(val uuid: UUID, val playerName: String, val itemId: Int, val amount: Int)

/** 銘柄の登録。base64 はアイテムの実体を文字列にしたもの */
data class RegisterItemBody(
    val requestId: UUID,
    val orderUuid: UUID?,
    val orderPlayerName: String?,
    val itemKey: String,
    val itemName: String,
    val initialPrice: Long,
    val tick: Double,
    val base64: String,
)

/** 銘柄の削除 */
data class UnregisterItemBody(
    val requestId: UUID,
    val orderUuid: UUID?,
    val orderPlayerName: String?,
)

////////////////////////////////
//      応答
////////////////////////////////

/** 1銘柄の在庫。amount は変更後(または現在)の在庫 */
data class StorageAmountResponse(val uuid: String, val itemId: Int, val itemKey: String, val amount: Int)

/** プレイヤーが在庫を持っている銘柄の一覧。在庫が 0 の銘柄は含まない */
data class StorageListResponse(val uuid: String, val items: List<StorageItemResponse>?)

data class StorageItemResponse(val itemId: Int, val itemKey: String, val amount: Int)

/** 譲渡の結果。数量は、どちらも譲渡した後の在庫 */
data class StorageTransferResponse(
    val itemId: Int,
    val itemKey: String,
    val fromUuid: String,
    val fromAmount: Int,
    val toUuid: String,
    val toAmount: Int,
)

/**
 * まとめて増やした結果。
 *
 * @param applied 在庫に入った項目の数
 * @param rejected 受け付けられなかった項目。在庫には入っていない
 */
data class StorageAddBatchResponse(val applied: Int, val rejected: List<StorageBatchRejectionResponse>?)

/** reason は ItemNotFound(未登録のアイテム)か InsufficientStock(上限超過) */
data class StorageBatchRejectionResponse(val uuid: String, val itemId: Int, val amount: Int, val reason: String)

/** 全銘柄。itemsVersion は、銘柄が追加・削除されると変わる */
data class ItemListResponse(val itemsVersion: String, val items: List<ItemResponse>?)

data class ItemResponse(
    val itemId: Int,
    val itemKey: String,
    val itemName: String?,
    val price: Double,
    val bid: Double,
    val ask: Double,
    val tick: Double,
    val base64: String?,
)

data class ItemUnregisteredResponse(val itemId: Int, val itemKey: String)

/**
 * サービスの稼働確認(GET /api/Health)。サービスが動いていれば常に 200 で返る。
 * データベースが使えない場合は database が、銀行で入金・出金ができない場合は bank が false になる。
 * bankStatus は銀行の状態(Ok、Unavailable、Unauthorized、Forbidden、Unexpected)。
 * Man10MarketService 0.1.2 までは返らないので、null になる。
 */
data class HealthResponse(
    val service: String?,
    val serverTimeUtc: String?,
    val startedAtUtc: String?,
    val uptimeSeconds: Long,
    val database: Boolean,
    val bank: Boolean,
    val bankStatus: String?,
)

/** 市場全体の現在の状態。毎秒取得する */
data class SnapshotResponse(
    val version: String,
    val marketOpen: Boolean,
    val itemsVersion: String,
    val prices: List<SnapshotPriceResponse>?,
)

data class SnapshotPriceResponse(
    val itemId: Int,
    val bid: Double,
    val ask: Double,
    val price: Double,
    val high: Double,
    val low: Double,
    /** 最後に約定した単価。一度も約定していなければ 0 */
    val lastTradePrice: Double,
)
