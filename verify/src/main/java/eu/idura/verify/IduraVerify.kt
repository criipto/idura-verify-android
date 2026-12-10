package eu.idura.verify

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.browser.auth.AuthTabIntent
import androidx.browser.auth.AuthTabIntent.AuthResult
import androidx.browser.customtabs.CustomTabsClient
import androidx.core.net.toUri
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.auth0.jwt.exceptions.JWTVerificationException
import eu.idura.verify.eid.EID
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.android.Android
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.forms.submitForm
import io.ktor.http.parametersOf
import io.ktor.serialization.kotlinx.json.json
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.Span
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys
import net.openid.appauth.AppAuthConfiguration
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationManagementRequest
import net.openid.appauth.AuthorizationManagementResponse
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationRequest.ResponseMode
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.EndSessionRequest
import net.openid.appauth.EndSessionResponse
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.browser.AnyBrowserMatcher
import net.openid.appauth.browser.BrowserMatcher
import net.openid.appauth.browser.BrowserSelector
import net.openid.appauth.browser.Browsers
import net.openid.appauth.browser.VersionedBrowserMatcher
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.time.Duration.Companion.minutes
import android.content.Context as AndroidContext
import com.auth0.jwt.JWT as Auth0JWT
import io.opentelemetry.context.Context as OtelContext

internal const val TAG = "IduraVerify"
internal const val APPSWITCH_QUERY_PARAM = "idura_android_sdk_appswitch"

private const val BRAVE = "com.brave.browser"
private const val MOTO_PHISHING_DETECTION_ACTION =
  "com.motorola.intent.action.EXECUTE_PHISHING_DETECTION"

private enum class TabType {
  CustomTab(),
  AuthTab(),
}

private sealed class CustomTabResult {
  class CustomTabSuccess(
    val resultUri: Uri,
  ) : CustomTabResult()

  class CustomTabFailure(
    val ex: AuthorizationException,
  ) : CustomTabResult()
}

enum class Prompt(
  internal val str: String,
) {
  Login("login"),
  None("none"),
  Consent("consent"),
  ConsentRevoke("consent_revoke"),
}

enum class Action {
  Login,
  Confirm,
  Accept,
  Approve,
  Sign,
}

class IduraVerify private constructor(
  private val clientID: String,
  private val domain: String,
  private val redirectUri: Uri,
  private val activity: Activity,
  private val lifecycleOwner: LifecycleOwner,
  private val activityResultRegistry: ActivityResultRegistry,
) : DefaultLifecycleObserver {
  /**
   * Construct against a [ComponentActivity], which is both the lifecycle owner and the source of
   * the activity result registry the browser result comes back through. Nothing further is
   * required of the host.
   */
  constructor(
    clientID: String,
    domain: String,
    redirectUri: Uri = "https://$domain/android/callback".toUri(),
    activity: ComponentActivity,
  ) : this(
    clientID = clientID,
    domain = domain,
    redirectUri = redirectUri,
    activity = activity,
    lifecycleOwner = activity,
    activityResultRegistry = activity.activityResultRegistry,
  )

  /**
   * Construct against any [Activity]. Which machinery the browser result comes back through follows
   * the activity in hand: one that offers an activity result registry — every [ComponentActivity],
   * and any other [ActivityResultRegistryOwner] — has its own used, and an activity that offers none
   * is launched through [Activity.startActivityForResult], which the host has to route back by
   * forwarding its `onActivityResult` to [handleActivityResult]. Without that forwarding a login
   * never returns.
   *
   * Forwarding to an instance whose activity did turn out to own a registry is a no-op, so a caller
   * that cannot know the runtime type — a plugin handed an `Activity` — should forward
   * unconditionally.
   *
   * The activity has to implement [LifecycleOwner], because the instance follows the host's
   * lifecycle: it initializes once the host reaches CREATED, and releases what it holds when the
   * host is destroyed. Every [ComponentActivity] is one, and a plain activity is expected to drive a
   * `LifecycleRegistry` from its own lifecycle callbacks — that is the whole of what the SDK needs
   * from it. An activity that is not a [LifecycleOwner] is rejected with an
   * [IllegalArgumentException].
   */
  constructor(
    clientID: String,
    domain: String,
    redirectUri: Uri = "https://$domain/android/callback".toUri(),
    activity: Activity,
  ) : this(
    clientID = clientID,
    domain = domain,
    redirectUri = redirectUri,
    activity = activity,
    lifecycleOwner =
      activity as? LifecycleOwner
        ?: throw IllegalArgumentException(
          "$activity has to implement LifecycleOwner for the SDK to follow its lifecycle",
        ),
    // Decided on the activity in hand rather than on the type the call site declared, so that an
    // activity reaching this constructor through an `Activity`-typed reference — which is all an
    // embedding framework's plugin is handed — behaves the same as it would through the one above. That also
    // keeps a host's choice of base class from quietly deciding whether forwarding is load-bearing.
    //
    // On the interface rather than on `ComponentActivity`, which is the only Activity in androidx
    // implementing it but not the only one that can: a host offering a registry gets it used, rather
    // than silently bypassed in favour of ours — which would then need the `onActivityResult`
    // forwarding such a host has no reason to be doing.
    activityResultRegistry =
      (activity as? ActivityResultRegistryOwner)?.activityResultRegistry
        ?: HostActivityResultRegistry(activity),
  )

  // Ahead of the property initializers below, because `Tracing` starts an exporter thread and
  // nothing shuts it down if construction fails afterwards: `onDestroy` only runs once we have
  // registered as a lifecycle observer, which happens later still.
  init {
    requireBareHost(domain)

    require(redirectUri.scheme == "https") {
      "redirectUri must use https scheme"
    }

    // The auth tab is handed the host and path to recognise the callback by, see `launchBrowser`.
    // An opaque URI such as `https:callback` has neither, and passes the scheme check above.
    require(!redirectUri.host.isNullOrBlank()) {
      "redirectUri must have a host, got \"$redirectUri\""
    }

    require(!redirectUri.path.isNullOrEmpty()) {
      "redirectUri must have a path, got \"$redirectUri\""
    }
  }

  private val httpClient =
    HttpClient(Android) {
      install(ContentNegotiation) {
        json()
      }
    }

  /**
   * The AppAuth authorization service, which provides helper methods for OIDC operations, and manages the browser.
   * The service needs access to the activity, so it is initialized in `onCreate`.
   */
  private lateinit var authorizationService: AuthorizationService

  /**
   * The type of browser tab to user, either custom tab or auth tab.
   * Determining the supported browser requires an activity, so this is set in `onCreate`.
   */
  private lateinit var tabType: TabType

  /**
   * An activity result launcher, used to a launch an auth tab intent and listen for the result.
   * See https://developer.android.com/training/basics/intents/result
   */
  private lateinit var authTabIntentLauncher: ActivityResultLauncher<Intent>

  /**
   * An activity result launcher, used to a launch a custom tab intent and listen for the result.
   * See https://developer.android.com/training/basics/intents/result
   */
  private lateinit var customTabIntentLauncher: ActivityResultLauncher<Uri>

  /**
   * The keys the activity result registry files our launchers under. They have to be stable across
   * process death, because that is what a result arriving while our process was dead is delivered
   * against. The client ID and domain are part of the key so that two differently configured
   * instances can share one activity; two instances configured identically would collide, so the
   * constructor rejects the second one, see [liveLauncherKeys].
   */
  private val authTabLauncherKey = "eu.idura.verify.authTab:$domain:$clientID"
  private val customTabLauncherKey = "eu.idura.verify.customTab:$domain:$clientID"

  private val tracing = Tracing(domain)
  private val tracer =
    tracing.getTracer(BuildConfig.LIBRARY_PACKAGE_NAME, BuildConfig.VERSION)

  private var browserDescription: String? = null
  private val getIduraJWKS = cacheResult(lifecycleOwner.lifecycleScope, this::loadIduraJWKS)
  private val getIduraOIDCConfiguration =
    cacheResult(lifecycleOwner.lifecycleScope, this::loadIduraOIDCConfiguration)

  private var foundASuitableBrowser = false
  private var browserNeedsContinueButton = false
  private var hasMotoPhishingDetection = false

  // Must be initialized before the init block: register() below replays a result queued while the
  // process was dead synchronously, and the result handlers resume this slot. With no login in
  // flight the slot holds no continuation, so such a replay is dropped, which is what we want —
  // the coroutine that was waiting for it died with the process.
  private val browserFlowSlot = BrowserFlowSlot<Uri>()

  /**
   * Held for the whole of [login], from before the PAR request until the result is in hand, so an
   * overlapping call is turned away with [LoginAlreadyInProgressException] rather than spending a
   * round trip on a login that could never reach the browser. Atomic because [login] is a suspend
   * function a consumer may call from any dispatcher, and two racing calls both getting past the
   * check is the one thing it exists to prevent.
   */
  private val loginInProgress = AtomicBoolean(false)

  init {
    // Sharing the host's registry, two identically configured instances would take each other's
    // browser results: `register` silently hands an existing key's callbacks to the later
    // registration, leaving the displaced instance's in-flight login suspended forever. Claim our
    // keys up front so the collision fails at construction instead. Enforced against every kind of
    // host, including one we bring a registry of our own for and where nothing would collide, so
    // that a base class cannot decide whether a second instance is allowed. Before the lifecycle
    // observer below, so a rejected instance leaves nothing behind.
    if (!liveLauncherKeys.getOrPut(activity) { mutableSetOf() }.add(authTabLauncherKey)) {
      throw DuplicateInstanceException(
        "An IduraVerify instance for clientID \"$clientID\" and domain \"$domain\" is already " +
          "active on this activity. Reuse that instance instead of constructing another.",
      )
    }

    lifecycleOwner.lifecycle.addObserver(this)

    // Register against the registry directly rather than via
    // `ComponentActivity.registerForActivityResult`, which refuses to register once the activity
    // is STARTED. That check exists to keep the keys it generates as `activity_rq#<n>`
    // reproducible across process death, which only holds if every launcher in the activity is
    // registered unconditionally and in the same order every time. Supplying our own keys gives us
    // that stability without the constructor having to run before the activity starts, which
    // consumers embedding us in Flutter or React Native cannot arrange. In exchange we own the
    // unregistering, see `onDestroy`.
    authTabIntentLauncher =
      activityResultRegistry.register(
        authTabLauncherKey,
        AuthTabIntent.AuthenticateUserResultContract(),
        this::handleAuthTabResult,
      )

    customTabIntentLauncher =
      activityResultRegistry.register(
        customTabLauncherKey,
        object : ActivityResultContract<Uri, CustomTabResult>() {
          override fun createIntent(
            context: AndroidContext,
            input: Uri,
          ): Intent {
            Log.d(TAG, "Creating custom tab intent")

            val customTabIntent =
              authorizationService
                .createCustomTabsIntentBuilder(input)
                .setSendToExternalDefaultHandlerEnabled(true)
                .build()
            // The builder only names the browser while its Custom Tabs service is connected. Once the
            // browser's process dies, an unpinned intent goes to the default browser, or to the
            // system's chooser when there is none, whichever browser we selected.
            authorizationService.browserDescriptor?.let {
              customTabIntent.intent.setPackage(it.packageName)
            }

            return CustomTabActivity.createIntent(activity, customTabIntent.intent.setData(input))
          }

          override fun parseResult(
            resultCode: Int,
            intent: Intent?,
          ): CustomTabResult {
            Log.d(TAG, "Parsing result from custom tab intent")
            // fromIntent refuses a null intent outright, so only ask it about a real one.
            val ex = intent?.let { AuthorizationException.fromIntent(it) }
            val resultUri = intent?.data

            return if (ex != null) {
              CustomTabResult.CustomTabFailure(ex)
            } else if (resultUri == null) {
              // Neither an exception nor a callback URI: a login interrupted by process death
              // is replayed at construction as a bare RESULT_CANCELED with no intent. Treat it
              // as the cancellation it is.
              CustomTabResult.CustomTabFailure(
                AuthorizationException.GeneralErrors.USER_CANCELED_AUTH_FLOW,
              )
            } else {
              CustomTabResult.CustomTabSuccess(resultUri)
            }
          }
        },
        this::handleCustomTabResult,
      )

    // Load the OIDC config and JWKS configuration, so it is ready when the user initiates a login
    lifecycleOwner.lifecycleScope.launch {
      async { runCatching { getIduraOIDCConfiguration() } }
      async { runCatching { getIduraJWKS() } }
    }
  }

  override fun onCreate(owner: LifecycleOwner) {
    hasMotoPhishingDetection =
      activity.packageManager
        .queryIntentActivities(Intent(MOTO_PHISHING_DETECTION_ACTION), 0)
        .isNotEmpty()

    tabType =
      // The customTab/authTab flavors pin the tab type so tests can exercise each
      // path deterministically. The published artifact is the automaticTabSelection
      // flavor (TAB_TYPE == "AUTO"), so consumers always fall through to auto-select;
      // the override only fires for the flavors the example app builds. Not gated on
      // BuildConfig.DEBUG so the instrumented tests can force a tab type against the
      // minified release build.
      if (BuildConfig.TAB_TYPE != "AUTO") {
        when (BuildConfig.TAB_TYPE) {
          "CUSTOM_TAB" -> TabType.CustomTab
          "AUTH_TAB" -> TabType.AuthTab
          else -> throw Error("Unsupported tab type override, ${BuildConfig.TAB_TYPE}")
        }
      } else if (hasMotoPhishingDetection) {
        // Moto Secure's phishing protection intercepts the Auth Tab launch and relaunches it in a
        // way that makes Chrome open an ordinary tab, so the login always ends as a cancellation.
        // Custom Tabs survive the interception. Whether the protection is switched on is not
        // readable, so its presence decides.
        TabType.CustomTab
      } else if (CustomTabsClient.isAuthTabSupported(
          activity,
          Browsers.Chrome.PACKAGE_NAME,
        )
      ) {
        TabType.AuthTab
      } else {
        TabType.CustomTab
      }

    verifyAppLink(redirectUri)

    val (browserName, browserMatcher) = findSuitableBrowser()

    authorizationService =
      AuthorizationService(
        activity,
        AppAuthConfiguration
          .Builder()
          .setBrowserMatcher(
            browserMatcher,
          ).build(),
      )

    // Yes, users could have no browsers installed, and any preinstalled browsers disabled.
    if (browserName != null) {
      foundASuitableBrowser = true

      val versionName = activity.packageManager.getPackageInfo(browserName, 0).versionName
      browserDescription = "$browserName $versionName, $tabType"
      browserNeedsContinueButton =
        tabType == TabType.CustomTab &&
        browserName == Browsers.Chrome.PACKAGE_NAME &&
        (versionName?.substringBefore('.')?.toIntOrNull() ?: Int.MAX_VALUE) < 117
      Log.i(TAG, "Using $browserDescription")
    }
  }

  private fun findSuitableBrowser(): Pair<String?, BrowserMatcher> =
    when (tabType) {
      // When using an auth tab, we do not need the internal browser matching logic from appauth
      TabType.AuthTab -> {
        Pair(Browsers.Chrome.PACKAGE_NAME, BrowserMatcher { false })
      }

      TabType.CustomTab -> {
        val preferredBrowser =
          listOf(
            Pair(Browsers.Chrome.PACKAGE_NAME, VersionedBrowserMatcher.CHROME_CUSTOM_TAB),
            Pair(Browsers.SBrowser.PACKAGE_NAME, VersionedBrowserMatcher.SAMSUNG_CUSTOM_TAB),
            Pair(BRAVE, BrowserMatcher { it.packageName == BRAVE }),
          ).find {
            // Find the first of our preferred browsers, which is able to open a custom tab.
            CustomTabsClient.getPackageName(
              activity,
              listOf(it.first),
              true,
            ) != null
          }

        // If we found any of our preferred browsers above, use that.
        preferredBrowser
          // Otherwise, let appauth find the default browser
          ?: Pair(
            BrowserSelector
              .select(
                activity,
                AnyBrowserMatcher.INSTANCE,
              )?.packageName,
            AnyBrowserMatcher.INSTANCE,
          )
      }
    }

  /**
   * Verify that app links are correctly configured to open in the consuming application.
   */
  private fun verifyAppLink(uri: Uri) {
    val intent =
      Intent().apply {
        data = uri
        action = Intent.ACTION_VIEW
        addCategory(Intent.CATEGORY_DEFAULT)
        addCategory(Intent.CATEGORY_BROWSABLE)
        `package` = activity.packageName
      }

    if (intent.resolveActivity(activity.packageManager) == null) {
      Log.w(TAG, "App link is not correctly configured for $uri")
    }

    val appLinkState = appLinkState(activity, uri.host!!)
    if (appLinkState != null && !appLinkState.opensInApp) {
      Log.w(
        TAG,
        "Android will not open $uri in ${activity.packageName} (domain state: " +
          "${appLinkState.hostState}, link handling allowed: " +
          "${appLinkState.linkHandlingAllowed}). Check that " +
          "https://${uri.host}/.well-known/assetlinks.json lists this package with one of " +
          signingCertificateFingerprints(activity).joinToString(", "),
      )
    }
  }

  override fun onResume(owner: LifecycleOwner) {
    // Android hands an activity its `onActivityResult` before `onResume`, and the result handlers
    // clear the slot synchronously while the result is being dispatched. So a login still parked in
    // the slot as the host resumes means no result reached us, and where we brought our own registry
    // the overwhelmingly likely reason is a host that never forwards `onActivityResult` — a host
    // whose own registry we are using cannot have that bug, it does the routing itself.
    //
    // The resume the browser was launched from does not trip this: a login starts from user
    // interaction, so the host is already RESUMED by the time the slot fills, and it only resumes
    // again after having paused for the browser.
    //
    // A warning and nothing more, because a resume with a login genuinely still in flight does
    // happen — split screen resumes us alongside the browser, and a login started before the host
    // ever resumed lands here too. Failing that login would be worse than a stray log line.
    if (activityResultRegistry is HostActivityResultRegistry && browserFlowSlot.isAwaiting) {
      Log.w(
        TAG,
        "Resumed while still awaiting a browser result — is the host forwarding " +
          "onActivityResult to IduraVerify.handleActivityResult()? Without that, login() never " +
          "returns.",
      )
    }
  }

  override fun onDestroy(owner: LifecycleOwner) {
    // Registering with our own key installs no lifecycle observer, so nothing releases the
    // callbacks for us. Left registered they would keep this instance, and everything it holds,
    // reachable from the registry for as long as the activity lives.
    //
    // Guarded because we observe the lifecycle from part way through the constructor: anything
    // that throws after `addObserver` leaves a half built instance still registered as an
    // observer, and this then runs against fields that were never assigned. Releasing what does
    // exist beats masking the original failure with an NPE from the cleanup path.
    if (::authTabIntentLauncher.isInitialized) authTabIntentLauncher.unregister()
    if (::customTabIntentLauncher.isInitialized) customTabIntentLauncher.unregister()
    liveLauncherKeys[activity]?.remove(authTabLauncherKey)
    if (::authorizationService.isInitialized) authorizationService.dispose()
    tracing.close()
    httpClient.close()
  }

  /**
   * Hand the SDK a result from the host activity's `onActivityResult`. Only needed when the host
   * activity offers no activity result registry of its own — every [ComponentActivity] does, as does
   * any other [ActivityResultRegistryOwner], and such a host routes results to the SDK through it.
   * On that path this returns `false` for every request code rather than delivering the result a
   * second time, so forwarding is safe from a host that cannot know which of the two it is.
   *
   * @return whether the request code belonged to this instance, which is what an `onActivityResult`
   *   override needs in order to decide whether to handle the result itself.
   */
  fun handleActivityResult(
    requestCode: Int,
    resultCode: Int,
    data: Intent?,
  ): Boolean =
    activityResultRegistry is HostActivityResultRegistry &&
      activityResultRegistry.dispatchResult(requestCode, resultCode, data)

  private fun handleResultUri(uri: Uri) {
    if (!browserFlowSlot.resume(uri)) {
      recordDroppedBrowserResult("uri", exceptionName = null)
    }
  }

  private fun handleException(ex: Exception) {
    if (!browserFlowSlot.fail(ex)) {
      recordDroppedBrowserResult("exception", exceptionName = ex::class.simpleName)
    }
  }

  /**
   * A browser result arriving with no login in flight is most likely a login interrupted by
   * process death, replayed by the activity result registry when the constructor re-registers.
   * We drop it — the coroutine that wanted it died with the process — but record that it
   * happened, to learn whether surviving process death is worth building. Deliberately coarse:
   * the callback URI carries the authorization code, so neither it nor anything derived from it
   * may end up in telemetry or the log.
   */
  private fun recordDroppedBrowserResult(
    result: String,
    exceptionName: String?,
  ) {
    Log.w(
      TAG,
      "Dropped a browser result ($result) because no login was in flight — " +
        "most likely a login interrupted by process death",
    )

    tracer
      .spanBuilder("dropped browser result")
      .setNoParent()
      .setAttribute("result", result)
      .apply { if (exceptionName != null) setAttribute("exception", exceptionName) }
      .startSpan()
      .end()
  }

  private fun handleCustomTabResult(result: CustomTabResult) {
    Log.i(TAG, "Handling custom tab result $result")

    when (result) {
      is CustomTabResult.CustomTabFailure -> handleException(result.ex.toIduraVerifyException())
      is CustomTabResult.CustomTabSuccess -> handleResultUri(result.resultUri)
    }
  }

  private fun handleAuthTabResult(result: AuthResult) {
    Log.i(TAG, "Handling auth tab result. Code: ${result.resultCode}")

    when (result.resultCode) {
      AuthTabIntent.RESULT_OK -> {
        handleResultUri(result.resultUri!!)
      }

      AuthTabIntent.RESULT_CANCELED -> {
        handleException(UserCancelledException())
      }

      AuthTabIntent.RESULT_UNKNOWN_CODE -> {
        handleException(IduraVerifyInternalException("Auth Tab returned unknown code"))
      }

      AuthTabIntent.RESULT_VERIFICATION_FAILED -> {
        handleException(
          RedirectVerificationFailedException(
            redirectUri = redirectUri,
            packageName = activity.packageName,
            signingCertificateFingerprints = signingCertificateFingerprints(activity),
          ),
        )
      }

      AuthTabIntent.RESULT_VERIFICATION_TIMED_OUT -> {
        handleException(IduraVerifyInternalException("Auth Tab verification timed out"))
      }
    }
  }

  /**
   * A lifecycle still sitting at INITIALIZED never dispatched ON_CREATE, so [onCreate] never ran and
   * there is neither a tab type, an authorization service nor a browser to work with. Left to fail
   * on its own the flow would blame the device — `foundASuitableBrowser` is false, so a login throws
   * [NoSuitableBrowserException] — and send a consumer whose hand-driven `LifecycleRegistry` is the
   * real problem off checking browser installs.
   *
   * An [IllegalStateException] rather than an [IduraVerifyException], for the same reason the
   * constructor's checks are: this is a wiring bug in the host, deterministic from the very first
   * call, and it is meant to reach whoever is building the integration. Wrapped as an SDK exception
   * it would instead land in the consumer's "login failed" handler and be shown to the user.
   */
  private fun checkLifecycleWasDriven() {
    check(lifecycleOwner.lifecycle.currentState != Lifecycle.State.INITIALIZED) {
      "The host activity's lifecycle never reached CREATED, so the SDK could not initialize — is " +
        "your LifecycleRegistry being driven from the activity's lifecycle callbacks?"
    }
  }

  /**
   * Start a login, returning the verified ID token and the trace ID for the login flow.
   *
   * The SDK provides builder classes for some of the eIDs supported by Idura Verify. You should use these when possible, since they provide helper methods for the scopes and login hints supported by the specific eID provider. For example, Danish MitID supports SSN prefilling, which you can access using the `prefillSsn` method.
   *
   * Only one login can be in flight per instance. Calling this while an earlier call has not
   * returned yet rejects the new call and leaves the running one alone.
   *
   * @param eid The eID to login with.
   * @param prompt The OIDC prompt, see https://openid.net/specs/openid-connect-core-1_0.html#AuthRequest
   *
   * @return A [LoginResult] containing the verified JWT and the OpenTelemetry trace ID for the
   *   login flow. On failure, an [IduraVerifyException] is thrown with the trace ID available
   *   on [IduraVerifyException.traceId].
   *
   * @throws LoginAlreadyInProgressException if a login started from this instance has not
   *   returned yet. Thrown before any network request is made.
   *
   * @sample eu.idura.verify.samples.loginSample1
   */
  suspend fun login(
    eid: EID<*>,
    prompt: Prompt? = null,
  ): LoginResult =
    tracer
      .spanBuilder(
        "android sdk login",
      ).setAttribute("acr_value", eid.acrValue)
      .setNoParent()
      .startAndRun { span ->
        val traceId = span.spanContext.traceId

        // Ahead of the PAR request, and of everything else the flow does: an overlapping login
        // could never be handed a browser result, so it is turned away before it costs the
        // consumer a network round trip. Outside the `try` below, so the rejected call does not
        // run the `finally` that releases the claim the running login holds.
        if (!loginInProgress.compareAndSet(false, true)) {
          throw LoginAlreadyInProgressException().also { it.traceId = traceId }
        }

        try {
          checkLifecycleWasDriven()

          if (!foundASuitableBrowser) {
            throw NoSuitableBrowserException()
          }

          val loginHints =
            mutableSetOf<String>().apply {
              if (!browserNeedsContinueButton) add("mobile:continue_button:never")
              addAll(eid.loginHints)
            }

          if (eid.supportsAppSwitch) {
            loginHints.add("appswitch:android")
            loginHints.add(
              "appswitch:resumeUrl:${redirectUri.buildUpon().appendQueryParameter(
                APPSWITCH_QUERY_PARAM,
                null,
              ).build()}",
            )
          }

          val scopes = eid.scopes + listOf("openid")

          if (eid.action != null) {
            loginHints.add("action:${eid.action!!.name.lowercase()}")
          }

          val authorizationRequest =
            AuthorizationRequest
              .Builder(
                getIduraOIDCConfiguration(),
                clientID,
                ResponseTypeValues.CODE,
                redirectUri,
              ).setScope(scopes.joinToString(" "))
              .setAdditionalParameters(mapOf("acr_values" to eid.acrValue))
              .setResponseMode(ResponseMode.QUERY)
              .setLoginHint(loginHints.joinToString(" "))
              .setPrompt(prompt?.str)
              .build()

          val parRequestUri = pushAuthorizationRequest(authorizationRequest, span)

          val callbackUri = launchBrowser(parRequestUri, span)

          val jwt =
            if (callbackUri.getQueryParameter("code") != null) {
              exchangeCode(authorizationRequest, callbackUri, span)
            } else {
              val error = callbackUri.getQueryParameter("error") ?: "unknown_error"
              val errorDescription = callbackUri.getQueryParameter("error_description")
              // OAuth 2.0's `access_denied` is the spec-standard signal that the user
              // declined the request at the IdP. Surface it as cancellation so consumers
              // only have to handle one cancellation type across the various paths.
              throw if (error == "access_denied") {
                UserCancelledException()
              } else {
                OAuthException(error = error, errorDescription = errorDescription)
              }
            }

          LoginResult(jwt = jwt, traceId = traceId)
        } catch (ex: IduraVerifyException) {
          ex.traceId = traceId
          throw ex
        } finally {
          // Every exit releases the claim — a returned result, a failure, and the cancellation
          // that arrives when the activity is torn down mid-login — so the next login can claim it.
          loginInProgress.set(false)
        }
      }

  private suspend fun exchangeCode(
    request: AuthorizationRequest,
    callbackUri: Uri,
    span: Span,
  ): JWT {
    val tokenResponse =
      tracer
        .spanBuilder(
          "code exchange",
        ).withSpanContext(span)
        .startAndRun {
          val response =
            AuthorizationResponse
              .Builder(request)
              .fromUri(callbackUri)
              .build()

          if (!validateState(request, response)) {
            throw IduraVerifyInternalException("State mismatch in OIDC response")
          }

          suspendCoroutine { continuation ->
            authorizationService.performTokenRequest(
              response.createTokenExchangeRequest(),
            ) { tokenResponse, ex ->
              if (ex != null) {
                continuation.resumeWithException(ex.toIduraVerifyException())
              } else {
                // From TokenResponseCallback - Exactly one of `response` or `ex` will be non-null. So
                // when we reach this line, we know that response is not null.
                continuation.resume(tokenResponse!!)
              }
            }
          }
        }

    return tracer.spanBuilder("JWT verification").withSpanContext(span).startAndRun {
      val idToken = tokenResponse.idToken!!
      try {
        val decodedJWT = Auth0JWT.decode(idToken)

        val keyId = decodedJWT.getHeaderClaim("kid").asString()
        val key =
          getIduraJWKS().getKeyByKeyId(keyId)
            ?: throw IduraVerifyInternalException("Unknown JWT signing key: $keyId")

        Auth0JWT
          .require(verificationAlgorithm(key))
          .withIssuer("https://$domain")
          // Require `aud` to contain our client_id (OIDC Core 1.0 §3.1.3.7). This also
          // guarantees `decodedJWT.audience` is non-empty when constructing `JWT` below.
          .withAudience(clientID)
          // Add five minutes of leeway when validating nbf and iat.
          .acceptLeeway(5.minutes.inWholeSeconds)
          .build()
          .verify(idToken)
        return@startAndRun JWT(decodedJWT)
      } catch (e: JWTVerificationException) {
        throw IduraVerifyInternalException("ID token verification failed", cause = e)
      }
    }
  }

  private fun validateState(
    request: AuthorizationManagementRequest,
    response: AuthorizationManagementResponse,
  ): Boolean {
    if (request.state != response.state) {
      Log.w(
        TAG,
        "State returned in authorization response (${response.state}) does not match state from request (${request.state}) - discarding response",
      )
      return false
    }
    return true
  }

  suspend fun logout(idToken: String?) =
    tracer
      .spanBuilder(
        "android sdk logout",
      ).setNoParent()
      .startAndRun { span ->
        try {
          checkLifecycleWasDriven()

          val endSessionRequest =
            EndSessionRequest
              .Builder(
                getIduraOIDCConfiguration(),
              ).setIdTokenHint(idToken)
              .setPostLogoutRedirectUri(redirectUri)
              .build()

          val callbackUri = launchBrowser(endSessionRequest.toUri(), span)

          val response =
            EndSessionResponse
              .Builder(endSessionRequest)
              .setState(
                callbackUri.getQueryParameter(
                  "state",
                ),
              ).build()

          if (!validateState(endSessionRequest, response)) {
            throw IduraVerifyInternalException("State mismatch in OIDC response")
          }
          true
        } catch (ex: IduraVerifyException) {
          ex.traceId = span.spanContext.traceId
          throw ex
        }
      }

  /**
   * Starts the PAR flow, as described in https://datatracker.ietf.org/doc/html/rfc9126
   */
  @OptIn(ExperimentalSerializationApi::class)
  private suspend fun pushAuthorizationRequest(
    authorizationRequest: AuthorizationRequest,
    span: Span,
  ): Uri =
    tracer
      .spanBuilder("push authorize request")
      .withSpanContext(span)
      .startAndRun { _ ->
        val authorizationRequestUri = authorizationRequest.toUri()

        // Resolved outside the try below so that a tenant whose discovery document omits the
        // endpoint gets an actionable error instead of a JSONException wrapped as a transport
        // failure.
        val parEndpoint =
          getIduraOIDCConfiguration()
            .discoveryDoc
            ?.docJson
            ?.optString("pushed_authorization_request_endpoint")
            ?.takeIf { it.isNotEmpty() }
            ?: throw IduraVerifyInternalException(
              "Discovery document for $domain advertises no pushed_authorization_request_endpoint",
            )

        // Ktor surfaces failures as a wide range of unrelated types — IOException from the engine,
        // a timeout, an engine specific wrapper — so catch broadly to keep the promise that every
        // SDK failure arrives as an IduraVerifyException. CancellationException is itself an
        // Exception, and swallowing it would turn Activity teardown mid-login into a bogus PAR
        // failure, so it is let through.
        val response =
          try {
            httpClient.submitForm(
              url = parEndpoint,
              formParameters =
                parametersOf(
                  authorizationRequestUri.queryParameterNames.associateWith { key ->
                    authorizationRequestUri.getQueryParameters(key)
                  },
                ),
            ) {
              // Propagate the login span, not the PAR span, so the server-side spans stay
              // siblings of ours rather than nesting under the client-side timing span.
              tracing.propagators().textMapPropagator.inject(
                span.storeInContext(OtelContext.current()),
                this,
                KtorRequestSetter,
              )
            }
          } catch (ex: CancellationException) {
            throw ex
          } catch (ex: Exception) {
            throw IduraVerifyInternalException("PAR request to $parEndpoint failed", cause = ex)
          }

        if (response.status.value != 201) {
          // Per RFC 9126 §2.3, PAR error responses use the OAuth 2.0 JSON error format.
          // Surface those to the consumer as OAuthException so e.g. a misconfigured
          // redirect_uri produces an actionable message rather than an opaque internal error.
          @Serializable()
          @JsonIgnoreUnknownKeys
          data class ParErrorResponse(
            val error: String,
            @SerialName("error_description")
            val errorDescription: String? = null,
          )
          val parsedError =
            runCatching { response.body<ParErrorResponse>() }.getOrNull()

          throw if (parsedError != null) {
            OAuthException(
              error = parsedError.error,
              errorDescription = parsedError.errorDescription,
            )
          } else {
            IduraVerifyInternalException(
              "PAR request failed: ${response.status.value} ${response.status.description}",
            )
          }
        }

        @Serializable()
        data class ParResponse(
          val request_uri: String,
          val expires_in: Int,
        )
        val parsedResponse =
          try {
            response.body<ParResponse>()
          } catch (ex: CancellationException) {
            throw ex
          } catch (ex: Exception) {
            throw IduraVerifyInternalException(
              "Could not parse the PAR response from $parEndpoint",
              cause = ex,
            )
          }

        getIduraOIDCConfiguration()
          .authorizationEndpoint
          .buildUpon()
          .appendQueryParameter("client_id", clientID)
          .appendQueryParameter(
            "request_uri",
            parsedResponse.request_uri,
          ).build()
      }

  private suspend fun launchBrowser(
    uri: Uri,
    span: Span,
  ): Uri =
    tracer
      .spanBuilder("launch browser")
      .setAttribute("browser", browserDescription ?: "unknown")
      .setAttribute("browser.needs_continue_button", browserNeedsContinueButton)
      .setAttribute("android.moto_phishing_detection", hasMotoPhishingDetection)
      .setAttribute("android.package_name", activity.packageName)
      .setAttribute(
        AttributeKey.stringArrayKey("android.signing_certificate_fingerprints"),
        signingCertificateFingerprints(activity),
      ).apply {
        val appLinkState = appLinkState(activity, redirectUri.host!!)
        setAttribute(
          "android.app_links.redirect_host_state",
          appLinkState?.hostState ?: "unavailable",
        )
        appLinkState?.let {
          setAttribute("android.app_links.link_handling_allowed", it.linkHandlingAllowed)
        }
      }.withSpanContext(span)
      .startAndRun { launchSpan ->
        var hostTask: BrowserFlowHostTask? = null
        try {
          browserFlowSlot.run {
            // For the redirect receiver, which needs it to return to the browser when it is started
            // in a task of its own. In here rather than ahead of `run`, so a flow the slot turns
            // away leaves the one in flight with its record.
            hostTask = BrowserFlowHostTask.record(activity.taskId, launchSpan)

            if (tabType == TabType.AuthTab) {
              // Open the Authorization URI in an Auth Tab if supported by chrome
              val authTabIntent = AuthTabIntent.Builder().build()

              // Auth tab will use the default browser, but we force it to use chrome.
              // In the future, other browser _could_ support the auth tab API (like they support custom tabs). But at the time of writing, only chrome supports it.
              authTabIntent.intent.`package` = Browsers.Chrome.PACKAGE_NAME
              authTabIntent.launch(
                authTabIntentLauncher,
                uri,
                redirectUri.host!!,
                redirectUri.path!!,
              )
            } else {
              // Fall back to a Custom Tab.
              customTabIntentLauncher.launch(uri)
            }
          }
        } finally {
          hostTask?.release()
        }
      }

  private suspend fun loadIduraJWKS() = fetchJwks(httpClient, domain)

  private suspend fun loadIduraOIDCConfiguration(): AuthorizationServiceConfiguration =
    suspendCoroutine { continuation ->
      AuthorizationServiceConfiguration.fetchFromIssuer(
        "https://$domain".toUri(),
      ) { serviceConfiguration, ex ->
        if (ex != null) {
          Log.e(TAG, "Failed to fetch OIDC configuration", ex)
          continuation.resumeWithException(
            IduraVerifyInternalException(
              "Failed to fetch OIDC configuration from https://$domain: " +
                (ex.errorDescription ?: ex.error ?: "type=${ex.type} code=${ex.code}"),
              cause = ex,
            ),
          )
        } else {
          Log.d(TAG, "Fetched OIDC configuration")
          continuation.resume(serviceConfiguration!!)
        }
      }
    }

  private companion object {
    /**
     * The launcher keys live instances hold, per activity. Lets the constructor reject a second
     * identically configured instance, which would otherwise silently take the first one's browser
     * results. Claimed keys are released in [onDestroy]; the weak keys cover activities that are
     * destroyed without it running.
     */
    val liveLauncherKeys = WeakHashMap<Activity, MutableSet<String>>()
  }
}

internal fun <T> cacheResult(
  scope: CoroutineScope,
  load: suspend () -> T,
): suspend () -> T {
  var cachedDeferred: Deferred<T>? = null
  return {
    // If there is currently no cached deferred, or if the current cached deferred has failed, create a new one
    if (cachedDeferred == null || cachedDeferred?.isCancelled == true) {
      cachedDeferred =
        scope.async {
          load()
        }
    }

    cachedDeferred.await()
  }
}
