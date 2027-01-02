package com.lunaexplorer.app.storage.b2

import com.backblaze.b2.client.B2AccountAuthorizer
import com.backblaze.b2.client.B2StorageClientWebifier
import com.backblaze.b2.client.contentSources.B2Headers
import com.backblaze.b2.client.contentSources.B2HeadersImpl
import com.backblaze.b2.client.exceptions.B2LocalException
import com.backblaze.b2.client.exceptions.B2UnauthorizedException
import com.backblaze.b2.client.structures.B2AccountAuthorization
import com.backblaze.b2.client.structures.B2Allowed
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// SDK 6.5 authorizes through v2, which rejects multi-bucket keys. The SDK calls this hook
// both at sign-in and when it needs a fresh token for an existing session.
internal class B2V4Authorizer(
    private val transport: B2HttpTransport, masterUrl: String, account: B2Account, userAgent: String,
) : B2AccountAuthorizer {
    private val url = masterUrl.trimEnd('/') + "/b2api/v4/b2_authorize_account"
    private val headers = B2HeadersImpl.builder()
        .set(B2Headers.USER_AGENT, userAgent)
        .set(B2Headers.AUTHORIZATION, "Basic " + Base64.getEncoder().encodeToString(
            "${account.keyId}:${account.applicationKey}".toByteArray()))
        .build()

    lateinit var summary: B2Auth
        private set

    override fun authorize(webifier: B2StorageClientWebifier): B2AccountAuthorization {
        val body = try {
            transport.authorization(url, headers)
        } catch (refused: B2UnauthorizedException) {
            refused.requestCategory = B2UnauthorizedException.RequestCategory.ACCOUNT_AUTHORIZATION
            throw refused
        }
        val response = try {
            json.decodeFromString<Response>(body)
        } catch (_: IllegalArgumentException) {
            // Serialization errors can include the token and the raw response.
            throw invalidReply()
        }
        val storage = response.apiInfo.storageApi
            ?: throw B2LocalException(NO_STORAGE, "The application key cannot access B2 storage")
        val allowed = storage.allowed
        if (response.accountId.isBlank() || response.authorizationToken.isBlank() ||
            storage.apiUrl.isBlank() || storage.downloadUrl.isBlank() || storage.absoluteMinimumPartSize <= 0 ||
            storage.recommendedPartSize < storage.absoluteMinimumPartSize || allowed.capabilities.isEmpty()) throw invalidReply()

        // An unnamed bucket is unavailable. Only a null list grants account-wide access.
        val buckets = allowed.buckets?.mapNotNull { bucket ->
            if (bucket.id.isBlank() || bucket.name?.isBlank() == true) throw invalidReply()
            bucket.name?.let { name -> B2BucketInfo(bucket.id, name) }
        }
        val current = B2Auth(response.accountId, buckets, allowed.namePrefix.orEmpty(),
            allowed.capabilities.toSet(), storage.recommendedPartSize, storage.absoluteMinimumPartSize)
        if (!::summary.isInitialized) summary = current
        else if (summary.accountId != current.accountId || summary.buckets?.toSet() != buckets?.toSet() ||
            summary.capabilities != current.capabilities || summary.namePrefix != current.namePrefix ||
            summary.minimumPartSize != current.minimumPartSize)
            throw B2LocalException(SCOPE_CHANGED, "B2 access changed. Reconnect the account.")

        val single = allowed.buckets?.singleOrNull()
        return B2AccountAuthorization(response.accountId, response.authorizationToken, storage.apiUrl,
            storage.downloadUrl, storage.recommendedPartSize, storage.absoluteMinimumPartSize,
            B2Allowed(allowed.capabilities, single?.id, single?.name, allowed.namePrefix), storage.s3ApiUrl)
    }

    @Serializable
    private class Response(val accountId: String, val authorizationToken: String, val apiInfo: ApiInfo)

    @Serializable
    private class ApiInfo(val storageApi: Storage? = null)

    @Serializable
    private class Storage(
        val apiUrl: String, val downloadUrl: String, val s3ApiUrl: String? = null,
        val absoluteMinimumPartSize: Long, val recommendedPartSize: Long, val allowed: Allowed,
    )

    @Serializable
    private class Allowed(val buckets: List<Bucket>?, val capabilities: List<String>, val namePrefix: String? = null)

    @Serializable
    private class Bucket(val id: String, val name: String?)

    companion object {
        const val SCOPE_CHANGED = "scope_changed"
        const val NO_STORAGE = "no_storage"
        private val json = Json { ignoreUnknownKeys = true }
        private fun invalidReply() = B2LocalException("parsing_failed", "Invalid B2 authorization response")
    }
}
