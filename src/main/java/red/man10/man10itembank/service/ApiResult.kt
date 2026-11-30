package red.man10.man10itembank.service

/**
 * Man10MarketService を呼んだ結果。
 *
 * 「断られた」「送っていない」「送ったが結果が分からない」を型で分け、呼び出し側が必ず判断するようにしている。
 * 現物のアイテムが動く操作では、この3つで取るべき行動が違う。
 * 前の2つは何も変更されていないので、現物を元に戻してよい。
 * 最後の1つは実行されたかもしれないので、同じ requestId で再送して結果を確かめるまで、現物を動かしてはいけない。
 */
sealed interface ApiResult<out T> {

    /** 成功。valueはレスポンスの本文 */
    data class Success<out T>(val value: T) : ApiResult<T>

    /**
     * サービスがエラーを返した。
     *
     * @param code 機械可読なエラーコード(InsufficientStock など)
     * @param message プレイヤーに見せられる日本語の説明
     * @param details エラーに付いている追加の情報(返金に失敗した金額など)。無ければ空
     */
    data class Rejected(
        val code: String,
        val message: String,
        val status: Int,
        val details: Map<String, String> = emptyMap(),
    ) : ApiResult<Nothing>

    /** 送っていない(接続できない、または接続を控えている)。何も変更されていない */
    data class NotSent(val message: String) : ApiResult<Nothing>

    /** 送ったが応答が無い。実行されたかどうかは分からない */
    data class Unknown(val message: String) : ApiResult<Nothing>
}

/** 取得した内容が、前回から変わっているかどうか */
sealed interface Fetched<out T> {

    /** 前回と同じ(304)。本文は無い */
    data object NotModified : Fetched<Nothing>

    /** 変わっている。etagは次回の取得で渡す値 */
    data class Changed<out T>(val etag: String?, val value: T) : Fetched<T>
}
