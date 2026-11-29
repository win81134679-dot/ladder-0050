package app.ladder.sync

import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import java.io.IOException

/**
 * 拿 Google 的 ID token 這一步。包成介面是因為真實版要系統的帳號選擇畫面，單元測試只能換假的。
 * 失敗一律丟 [SyncException]，訊息已經分好（取消、沒有帳號、其他），畫面不必認得 androidx 的例外。
 */
interface GoogleSignIn {
  suspend fun idToken(context: Context, serverClientId: String): String

  /** 登出時通知系統：下次不要自動選上次的帳號。失敗不影響登出。 */
  suspend fun clear(context: Context)
}

/** Credential Manager 的「用 Google 登入」，做法照 developer.android.com/identity/sign-in/credential-manager-siwg-implementation。 */
class CredentialManagerGoogleSignIn : GoogleSignIn {
  override suspend fun idToken(context: Context, serverClientId: String): String {
    val request = GetCredentialRequest.Builder()
      .addCredentialOption(GetSignInWithGoogleOption.Builder(serverClientId).build())
      .build()
    try {
      val credential = CredentialManager.create(context).getCredential(context, request).credential
      if (credential is CustomCredential && credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
        return GoogleIdTokenCredential.createFrom(credential.data).idToken
      }
      throw SyncException(SyncError.GoogleUnavailable("unexpected credential type"))
    } catch (e: SyncException) {
      throw e
    } catch (e: GetCredentialException) {
      throw SyncException(googleErrorOf(e))
    } catch (e: GoogleIdTokenParsingException) {
      throw SyncException(googleErrorOf(e))
    } catch (e: IOException) {
      throw SyncException(googleErrorOf(e))
    }
  }

  override suspend fun clear(context: Context) {
    runCatching { CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest()) }
  }
}

/** 取消與沒有帳號要分開講，其餘留下例外型別當代碼，方便回報問題。 */
fun googleErrorOf(t: Throwable): SyncError = when (t) {
  is GetCredentialCancellationException -> SyncError.GoogleCancelled
  is NoCredentialException -> SyncError.NoGoogleAccount
  is IOException -> SyncError.Network(t.message ?: t::class.java.simpleName)
  is GetCredentialException -> SyncError.GoogleUnavailable(t.type)
  else -> SyncError.GoogleUnavailable(t::class.java.simpleName)
}
