package com.ygsandbox.secureclient.domain.model

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("format")
sealed interface ArticleBodyRecipe {
    @Serializable
    @SerialName("article_html1")
    data class Html(val bodyId: String) : ArticleBodyRecipe

    @Serializable
    @SerialName("article_json1")
    data class Json(val blocks: String) : ArticleBodyRecipe
}

@Serializable
enum class ArticleBlockKind {
    @SerialName("heading") Heading,
    @SerialName("paragraph") Paragraph,
    @SerialName("quote") Quote,
    @SerialName("list_item") ListItem,
}

@Serializable
data class ArticleBlock(val kind: ArticleBlockKind, val text: String)
