package com.reactnativegleapsdk;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.bridge.ReactContextBaseJavaModule;
import com.facebook.react.bridge.ReactMethod;
import com.facebook.react.bridge.ReadableArray;
import com.facebook.react.bridge.ReadableMap;
import com.facebook.react.bridge.ReadableMapKeySetIterator;
import com.facebook.react.bridge.ReadableType;
import com.facebook.react.bridge.UiThreadUtil;
import com.facebook.react.bridge.WritableMap;
import com.facebook.react.bridge.WritableNativeMap;
import com.facebook.react.bridge.Promise;
import com.facebook.react.module.annotations.ReactModule;
import com.facebook.react.modules.core.DeviceEventManagerModule;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.gleap.APPLICATIONTYPE;
import io.gleap.GleapSessionProperties;
import io.gleap.GleapUserJwtProvider;
import io.gleap.SurveyType;
import io.gleap.callbacks.AiToolExecutedCallback;
import io.gleap.callbacks.GleapAgentToolHandler;
import io.gleap.callbacks.GleapAgentToolResultCallback;
import io.gleap.callbacks.GetActivityCallback;
import io.gleap.Gleap;
import io.gleap.GleapActivationMethod;
import io.gleap.GleapLogFlushHandler;
import io.gleap.GleapLogLevel;
import io.gleap.PrefillHelper;
import io.gleap.callbacks.ConfigLoadedCallback;
import io.gleap.callbacks.InitializedCallback;
import io.gleap.callbacks.CustomActionCallback;
import io.gleap.callbacks.FeedbackFlowStartedCallback;
import io.gleap.callbacks.FeedbackSendingFailedCallback;
import io.gleap.callbacks.FeedbackSentCallback;
import io.gleap.callbacks.OutboundSentCallback;
import io.gleap.callbacks.WidgetClosedCallback;
import io.gleap.callbacks.WidgetOpenedCallback;
import io.gleap.callbacks.RegisterPushMessageGroupCallback;
import io.gleap.callbacks.UnRegisterPushMessageGroupCallback;
import io.gleap.callbacks.BannerHeightChangedCallback;
import io.gleap.callbacks.NotificationUnreadCountUpdatedCallback;

@ReactModule(name = GleapsdkModule.NAME)
public class GleapsdkModule extends ReactContextBaseJavaModule {
  public static final String NAME = "Gleapsdk";
  private volatile boolean invalidated = false;
  private final Map<String, GleapAgentToolResultCallback> pendingAgentToolExecutions = new ConcurrentHashMap<>();
  private static final int AGENT_TOOL_PENDING_MAX = 32;
  private static final String[] ALLOWED_ATTACHMENT_TYPES = {
    "jpg", "jpeg", "svg", "png", "mp4", "webp", "xml", "plain", "json"
  };
  // setUserJwtProvider: the native SDK's token requests waiting for the JS provider.
  private final Map<String, GleapUserJwtProvider.Callback> pendingUserJwtRequests = new ConcurrentHashMap<>();
  // The native SDK stops waiting for a token after 10 s; an unanswered request is forgotten a little later.
  private static final long USER_JWT_REQUEST_FORGET_MS = 15000;
  // The native SDK asks one token at a time, so more than a few pending requests are stale ones.
  private static final int USER_JWT_PENDING_MAX = 16;
  private final Handler userJwtHandler = new Handler(Looper.getMainLooper());
  // Capture requests: log flushes the native SDK waits for (at most 500 ms) until JS has handed
  // over the network requests it still holds back, by flush id.
  private final Map<String, Runnable> pendingLogFlushes = new ConcurrentHashMap<>();

  // The native SDK loads its config once per process and fires configLoaded / initialized only
  // then. The JS side (e.g. the Android network logger) depends on configLoaded, so the config
  // is kept for the process and replayed when initialize is called again: after a JS reload
  // (dev reload, OTA update) or when the SDK was already initialized natively.
  @Nullable
  private static volatile String loadedFlowConfig = null;
  @Nullable
  private static volatile GleapsdkModule activeModule = null;

  public GleapsdkModule(ReactApplicationContext context) {
    super(context);
    activeModule = this;

    Gleap.getInstance().setGetActivityCallback(new GetActivityCallback() {
      @Override
      public Activity getActivity() {
        if (invalidated) {
          return null;
        }
        return context.getCurrentActivity();
      }
    });

    // Registered right away, so a config loaded by a native Gleap.initialize (e.g. in
    // Application.onCreate) before the JS initialize is not missed.
    registerConfigCallbacks();

    try {
      JSONObject body = new JSONObject();
      body.put("page", "MainActivity");
      Gleap.getInstance().trackEvent("pageView", body);
    } catch (Exception ex) {
    }
  }



  @Override
  @NonNull
  public String getName() {
    return NAME;
  }

  /**
   * Auto-configures the Gleap SDK from the remote config.
   *
   * @param projectId The Project ID (formerly "SDK key"), found in the Gleap dashboard
   *                  under Settings → Project → General. Passed to the native
   *                  Gleap.initialize(String, Application), which takes the same value.
   */
  @ReactMethod
  public void initialize(String projectId) {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            if (invalidated) {
              return;
            }
            ReactApplicationContext reactContext = getReactApplicationContext();
            Activity activity = reactContext.getCurrentActivity();
            Application application = null;
            if (activity != null) {
              application = activity.getApplication();
            } else {
              Context appContext = reactContext.getApplicationContext();
              if (appContext instanceof Application) {
                application = (Application) appContext;
              }
            }
            if (application == null) {
              return;
            }

            Gleap.getInstance().setApplicationType(APPLICATIONTYPE.REACTNATIVE);
            Gleap.initialize(projectId, application);

            try {
              JSONObject body = new JSONObject();
              body.put("page", "MainPage");
              Gleap.getInstance().trackEvent("pageView", body);
            } catch (Exception ignore) {}

            Gleap.getInstance().setWidgetOpenedCallback(new WidgetOpenedCallback() {
              @Override
              public void invoke() {
                emitToJs("widgetOpened", null);
              }
            });

            Gleap.getInstance().setAiToolExecutedCallback(new AiToolExecutedCallback() {
              @Override
              public void aiToolExecuted(JSONObject jsonObject) {
                emitToJs("toolExecution", jsonObject != null ? jsonObject.toString() : "{}");
              }
            });

            Gleap.getInstance().setWidgetClosedCallback(new WidgetClosedCallback() {
              @Override
              public void invoke() {
                emitToJs("widgetClosed", null);
              }
            });

            registerConfigCallbacks();

            Gleap.getInstance().setOutboundSentCallback(new OutboundSentCallback() {
              @Override
              public void invoke(JSONObject jsonObject) {
                emitToJs("outboundSent", jsonObject != null ? jsonObject.toString() : "{}");
              }
            });

            Gleap.getInstance().setFeedbackSentCallback(new FeedbackSentCallback() {
              @Override
              public void invoke(JSONObject jsonObject) {
                emitToJs("feedbackSent", jsonObject != null ? jsonObject.toString() : "{}");
              }
            });

            Gleap.getInstance().setFeedbackSendingFailedCallback(new FeedbackSendingFailedCallback() {
              @Override
              public void invoke(String message) {
                emitToJs("feedbackSendingFailed", message);
              }
            });

            Gleap.getInstance().setNotificationUnreadCountUpdatedCallback(new NotificationUnreadCountUpdatedCallback() {
              @Override
              public void invoke(int count) {
                emitToJs("notificationCountUpdated", count);
              }
            });

            Gleap.getInstance().setBannerHeightChangedCallback(new BannerHeightChangedCallback() {
              @Override
              public void invoke(int height) {
                emitToJs("bannerHeightChanged", height);
              }
            });

            Gleap.getInstance().registerCustomAction(new CustomActionCallback() {
              @Override
              public void invoke(String message, String shareToken) {
                JSONObject obj = new JSONObject();
                try {
                  obj.put("name", message);
                  if (shareToken != null) {
                    obj.put("shareToken", shareToken);
                  }
                } catch (JSONException e) {
                  e.printStackTrace();
                }
                emitToJs("customActionTriggered", obj.toString());
              }
            });

            Gleap.getInstance().setFeedbackFlowStartedCallback(new FeedbackFlowStartedCallback() {
              @Override
              public void invoke(String message) {
                emitToJs("feedbackFlowStarted", message);
              }
            });

            Gleap.getInstance().setRegisterPushMessageGroupCallback(new RegisterPushMessageGroupCallback() {
              @Override
              public void invoke(String pushMessageGroup) {
                emitToJs("registerPushMessageGroup", pushMessageGroup);
              }
            });

            Gleap.getInstance().setUnRegisterPushMessageGroupCallback(new UnRegisterPushMessageGroupCallback() {
              @Override
              public void invoke(String pushMessageGroup) {
                emitToJs("unregisterPushMessageGroup", pushMessageGroup);
              }
            });

            // Already initialized (JS reload, native initialize): the native SDK does not
            // load the config again, so hand the loaded one to this JS context.
            replayLoadedConfig();
          } catch (Exception ex) {
            System.out.println(ex);
          }
        }
      });
  }

  private void registerConfigCallbacks() {
    try {
      Gleap.getInstance().setConfigLoadedCallback(new ConfigLoadedCallback() {
        @Override
        public void configLoaded(JSONObject jsonObject) {
          String flowConfig = jsonObject != null ? jsonObject.toString() : "{}";
          loadedFlowConfig = flowConfig;
          emitToJs("configLoaded", flowConfig);
        }
      });

      Gleap.getInstance().setInitializedCallback(new InitializedCallback() {
        @Override
        public void initialized() {
          emitToJs("initialized", null);
        }
      });
    } catch (Exception ex) {
      System.out.println(ex);
    }
  }

  /**
   * Sends the config the native SDK already loaded (configLoaded, then initialized) to JS, like
   * the iOS SDK does when it is initialized again. Does nothing while the config is still
   * loading: the callbacks deliver it. The JS side handles the config once per JS context.
   */
  private void replayLoadedConfig() {
    String flowConfig = loadedFlowConfig;
    if (flowConfig == null) {
      return;
    }
    emitToJs("configLoaded", flowConfig);
    emitToJs("initialized", null);
  }

  private boolean emitToJs(String eventName, @Nullable Object data) {
    if (invalidated) {
      return false;
    }
    try {
      ReactApplicationContext reactContext = getReactApplicationContext();
      if (reactContext == null || !reactContext.hasActiveReactInstance()) {
        return false;
      }
      reactContext.getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter.class)
        .emit(eventName, data);
      return true;
    } catch (Exception ex) {
      System.out.println(ex);
      return false;
    }
  }

  @ReactMethod
  public void addListener(String eventName) {
    // Set up any upstream listeners or background tasks as necessary
  }

  @ReactMethod
  public void removeListeners(Integer count) {
    // Remove upstream listeners, stop unnecessary background tasks
  }

  /**
   * Start bug report manually by calling this function.
   */
  @ReactMethod
  public void open() {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            try {
              Gleap.getInstance().open();
            } catch (Exception e) {
              System.out.println(e);
            }
          }
        });
    } catch (NoUiThreadException e) {
      System.err.println(e.getMessage());
    }
  }

  @ReactMethod
  public void isUserIdentified(final Promise promise) {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            promise.resolve(Gleap.getInstance().isUserIdentified());
          } catch (Exception ex) {
            promise.resolve(false);
          }
        }
      });
  }

  @ReactMethod
  public void openProtectedFileFromUrl(final String url, final Promise promise) {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            promise.resolve(Gleap.getInstance().openProtectedFileFromUrl(url));
          } catch (Exception ex) {
            promise.resolve(false);
          }
        }
      });
  }

  @ReactMethod
  public void getIdentity(final Promise promise) {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            GleapSessionProperties gleapUser = Gleap.getInstance().getIdentity();
            if (gleapUser != null) {
              WritableMap map = new WritableNativeMap();

              map.putString("userId", gleapUser.getUserId());
              map.putString("phone", gleapUser.getPhone());
              map.putString("email", gleapUser.getEmail());
              map.putString("name", gleapUser.getName());
              map.putDouble("value", gleapUser.getValue());
              map.putDouble("sla", gleapUser.getSla());
              map.putString("plan", gleapUser.getPlan());
              map.putString("companyName", gleapUser.getCompanyName());
              map.putString("companyId", gleapUser.getCompanyId());
              map.putString("avatar", gleapUser.getAvatar());

              promise.resolve(map);
            } else {
              promise.resolve(null);
            }
          } catch (Exception ex) {
            promise.resolve(null);
          }
        }
      });
  }

  @ReactMethod
  public void close() {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            Gleap.getInstance().close();
          } catch (Exception ex) {
          }
        }
      });
  }

  @ReactMethod
  public void getBannerHeight(final Promise promise) {
    try {
      promise.resolve(Gleap.getInstance().getBannerHeight());
    } catch (Exception ex) {
      promise.resolve(0);
    }
  }

  @ReactMethod
  public void isOpened(final Promise promise) {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            promise.resolve(Gleap.getInstance().isOpened());
          } catch (Exception ex) {
            promise.resolve(false);
          }
        }
      });
  }

  /**
   * Show or hide the floating feedback button.
   */
  @ReactMethod
  public void showFeedbackButton(boolean show) {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            Gleap.getInstance().showFeedbackButton(show);
          } catch (Exception e) {
            System.out.println(e);
          }
        }
      });
  }

  /**
   * Start bug report manually by calling this function.
   */
  @ReactMethod
  public void startFeedbackFlow(String feedbackFlow, boolean showBackButton) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            try {
              Gleap.getInstance().startFeedbackFlow(feedbackFlow, showBackButton);
            } catch (Exception e) {
              System.out.println(e);
            }
          }
        });
    } catch (NoUiThreadException e) {
      System.err.println(e.getMessage());
    }
  }

  /**
   * Start bug report manually by calling this function.
   */
  @ReactMethod
  public void startClassicForm(String formId, boolean showBackButton) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            try {
              Gleap.getInstance().startClassicForm(formId, showBackButton);
            } catch (Exception e) {
              System.out.println(e);
            }
          }
        });
    } catch (NoUiThreadException e) {
      System.err.println(e.getMessage());
    }
  }

  private static Gleap.SEVERITY parseSeverity(@Nullable String priority) {
    if ("MEDIUM".equals(priority)) {
      return Gleap.SEVERITY.MEDIUM;
    }
    if ("HIGH".equals(priority)) {
      return Gleap.SEVERITY.HIGH;
    }
    return Gleap.SEVERITY.LOW;
  }

  /**
   * Manually start a silent bug reporting workflow.
   */
  @ReactMethod
  public void sendSilentCrashReport(
    String description,
    String priority) {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            Gleap.getInstance().sendSilentCrashReport(description, parseSeverity(priority));
          } catch (Exception ex) {
            System.out.println(ex);
          }
        }
      });
  }

  /**
   * Manually start a silent bug reporting workflow.
   */
  @ReactMethod
  public void sendSilentCrashReportWithExcludeData(
    String description,
    String priority,
    ReadableMap data) {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            JSONObject jsonObject = new JSONObject();
            try {
              jsonObject = GleapUtil.convertMapToJson(data);
            } catch (Exception ex) {
            }
            Gleap.getInstance().sendSilentCrashReport(description, parseSeverity(priority), jsonObject);
          } catch (Exception ex) {
            System.out.println(ex);
          }
        }
      });
  }

  @ReactMethod
  public void preFillForm(
    ReadableMap data) {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            JSONObject jsonObject = new JSONObject();
            try {
              jsonObject = GleapUtil.convertMapToJson(data);
            } catch (Exception ex) {
            }
            PrefillHelper.getInstancen().setPrefillData(jsonObject);
          } catch (Exception ex) {
            System.out.println(ex);
          }
        }
      });
  }

  @ReactMethod
  public void setLanguage(String language) {
    Gleap.getInstance().setLanguage(language);
  }

  @ReactMethod
  public void setNotificationContainerOffset(int x, int y) {
    Gleap.getInstance().setNotificationContainerOffset(x, y);
  }

  @ReactMethod
  public void enableDebugConsoleLog() {

  }

  private static boolean hasNonNull(JSONObject jsonObject, String key) {
    return jsonObject.has(key) && !jsonObject.isNull(key);
  }

  private GleapSessionProperties buildSessionProperties(@Nullable ReadableMap data) {
    GleapSessionProperties gleapUserSession = new GleapSessionProperties();
    if (data == null) {
      return gleapUserSession;
    }
    try {
      JSONObject jsonObject = GleapUtil.convertMapToJson(data);
      if (hasNonNull(jsonObject, "name")) {
        gleapUserSession.setName(jsonObject.getString("name"));
      }
      if (hasNonNull(jsonObject, "email")) {
        gleapUserSession.setEmail(jsonObject.getString("email"));
      }
      if (hasNonNull(jsonObject, "phone")) {
        gleapUserSession.setPhone(jsonObject.getString("phone"));
      }
      if (hasNonNull(jsonObject, "value")) {
        double value = jsonObject.optDouble("value", Double.NaN);
        if (!Double.isNaN(value)) {
          gleapUserSession.setValue(value);
        }
      }
      if (hasNonNull(jsonObject, "sla")) {
        double sla = jsonObject.optDouble("sla", Double.NaN);
        if (!Double.isNaN(sla)) {
          gleapUserSession.setSla(sla);
        }
      }
      if (hasNonNull(jsonObject, "plan")) {
        gleapUserSession.setPlan(jsonObject.getString("plan"));
      }
      if (hasNonNull(jsonObject, "companyName")) {
        gleapUserSession.setCompanyName(jsonObject.getString("companyName"));
      }
      if (hasNonNull(jsonObject, "companyId")) {
        gleapUserSession.setCompanyId(jsonObject.getString("companyId"));
      }
      if (hasNonNull(jsonObject, "avatar")) {
        gleapUserSession.setAvatar(jsonObject.getString("avatar"));
      }
      if (hasNonNull(jsonObject, "customData")) {
        JSONObject customData = jsonObject.optJSONObject("customData");
        if (customData != null) {
          gleapUserSession.setCustomData(customData);
        }
      }
    } catch (JSONException e) {
      e.printStackTrace();
    }
    return gleapUserSession;
  }

  @ReactMethod
  public void updateContact(ReadableMap data) {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            if (Gleap.getInstance() == null) {
              return;
            }
            Gleap.getInstance().updateContact(buildSessionProperties(data));
          } catch (Exception ex) {
            System.out.println(ex);
          }
        }
      });
  }

  @ReactMethod
  public void identify(String userid, ReadableMap data) {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            if (Gleap.getInstance() == null) {
              return;
            }
            Gleap.getInstance().identifyContact(userid, buildSessionProperties(data));
          } catch (Exception ex) {
            System.out.println(ex);
          }
        }
      });
  }

  @ReactMethod
  public void trackPage(String pageName) {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            if (pageName == null) {
              return;
            }
            JSONObject body = new JSONObject();
            body.put("page", pageName);
            Gleap.getInstance().trackEvent("pageView", body);
          } catch (Exception ignore) {
          }
        }
      });
  }

  @ReactMethod
  public void identifyWithUserHash(String userid, ReadableMap data, String hash) {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            if (Gleap.getInstance() == null) {
              return;
            }
            GleapSessionProperties gleapUserSession = buildSessionProperties(data);
            gleapUserSession.setHash(hash);
            Gleap.getInstance().identifyContact(userid, gleapUserSession);
          } catch (Exception ex) {
            System.out.println(ex);
          }
        }
      });
  }

  @ReactMethod
  public void clearIdentity() {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            Gleap.getInstance().clearIdentity();
          } catch (Exception ex) {
            System.out.println(ex);
          }
        }
      });
  }

  /**
   * Attaches custom data, which can be viewed in the BugBattle dashboard. New
   * data will be merged with existing custom data.
   *
   * @param customData The data to attach to a bug report.
   * @author BugBattle
   */
  @ReactMethod
  public void attachCustomData(ReadableMap customData) {
    try {
      JSONObject jsonObject = GleapUtil.convertMapToJson(customData);
      if (Gleap.getInstance() == null) {
        return;
      }
      Gleap.getInstance().attachCustomData(jsonObject);
    } catch (Exception e) {
      System.out.println(e);
    }

  }

  /**
   * Sets the data region of your Gleap project. Sets the API url, the websocket
   * url and the realtime host at once. Must be called before initialize. A manual
   * setter (setApiUrl, setWSApiUrl, setRealtimeHost) called after setRegion
   * overrides that single host.
   *
   * @param region "eu" | "us"
   */
  @ReactMethod
  public void setRegion(String region) {
    try {
      Gleap.getInstance().setRegion(region);
    } catch (Exception e) {
      System.out.println(e);
    }
  }

  /**
   * Used for dedicated server. Set the url, where bugs are reported to.
   *
   * @param apiUrl Url to the dedicated server.
   */
  @ReactMethod
  public void setApiUrl(String apiUrl) {
    try {
      Gleap.getInstance().setApiUrl(apiUrl);
    } catch (Exception e) {
      System.out.println(e);
    }
  }

  /**
   * Used for dedicated server. Set the websocket url.
   *
   * @param wsApiUrl Websocket url of the dedicated server.
   */
  @ReactMethod
  public void setWSApiUrl(String wsApiUrl) {
    try {
      Gleap.getInstance().setWSApiUrl(wsApiUrl);
    } catch (Exception e) {
      System.out.println(e);
    }
  }

  /**
   * Used for dedicated server. Set the realtime host.
   *
   * @param realtimeHost Realtime host of the dedicated server.
   */
  @ReactMethod
  public void setRealtimeHost(String realtimeHost) {
    try {
      Gleap.getInstance().setRealtimeHost(realtimeHost);
    } catch (Exception e) {
      System.out.println(e);
    }
  }

  /**
   * Frame url
   *
   * @param frameUrl Url to the dedicated server.
   */
  @ReactMethod
  public void setFrameUrl(String frameUrl) {
    try {
      Gleap.getInstance().setFrameUrl(frameUrl);
    } catch (Exception e) {
      System.out.println(e);
    }
  }

  /**
   * Banner url
   *
   * @param bannerUrl Url the banner widget is loaded from.
   */
  @ReactMethod
  public void setBannerUrl(String bannerUrl) {
    try {
      Gleap.getInstance().setBannerUrl(bannerUrl);
    } catch (Exception e) {
      System.out.println(e);
    }
  }

  /**
   * Modal url
   *
   * @param modalUrl Url the modal widget is loaded from.
   */
  @ReactMethod
  public void setModalUrl(String modalUrl) {
    try {
      Gleap.getInstance().setModalUrl(modalUrl);
    } catch (Exception e) {
      System.out.println(e);
    }
  }

  /**
   * Attach one key value pair to existing custom data.
   *
   * @param value The value you want to add
   * @param key   The key of the attribute
   * @author Gleap
   */
  @ReactMethod
  public void setCustomData(String key, String value) {
    Gleap.getInstance().setCustomData(key, value);
  }

  /**
   * Registers the handler for a dashboard-defined Frontend tool. Executions
   * round-trip to JS via the agentToolExecution event and sendAgentToolResult.
   * @param name The tool's runtime name as defined on the AI agent.
   */
  @ReactMethod
  public void registerAgentTool(String name) {
    try {
      if (name == null || name.isEmpty()) {
        return;
      }
      Gleap.getInstance().registerAgentTool(name, new GleapAgentToolHandler() {
        @Override
        public void execute(JSONObject params, GleapAgentToolResultCallback callback) {
          if (callback == null) {
            return;
          }
          String executionId = null;
          try {
            if (invalidated) {
              callback.onResult("Tool execution failed: React Native bridge is not active.");
              return;
            }
            if (pendingAgentToolExecutions.size() >= AGENT_TOOL_PENDING_MAX) {
              clearPendingAgentToolExecutions("Tool execution cancelled: too many pending requests.");
            }
            executionId = UUID.randomUUID().toString();
            pendingAgentToolExecutions.put(executionId, callback);

            JSONObject eventData = new JSONObject();
            eventData.put("executionId", executionId);
            eventData.put("name", name);
            eventData.put("params", params != null ? params : new JSONObject());

            if (!emitToJs("agentToolExecution", eventData.toString())) {
              GleapAgentToolResultCallback pending = pendingAgentToolExecutions.remove(executionId);
              if (pending != null) {
                pending.onResult("Tool execution failed: React Native bridge is not active.");
              }
            }
          } catch (Exception e) {
            GleapAgentToolResultCallback pending = executionId != null
              ? pendingAgentToolExecutions.remove(executionId)
              : callback;
            if (pending != null) {
              pending.onResult("Tool execution failed: " + e.getMessage());
            }
          }
        }
      });
    } catch (Exception e) {
      System.out.println("Error registering agent tool: " + e);
    }
  }

  /**
   * Customer identity: identifies the user with an identity token (JWT). See
   * Gleap.getInstance().setUserJwt.
   */
  @ReactMethod
  public void setUserJwt(String token) {
    try {
      Gleap.getInstance().setUserJwt(token);
    } catch (Exception e) {
      System.out.println("Error setting the user JWT: " + e);
    }
  }

  /**
   * Customer identity: caps how long a signed session stays signed (milliseconds).
   */
  @ReactMethod
  public void setSessionDuration(double milliseconds) {
    try {
      Gleap.getInstance().setSessionDuration((long) milliseconds);
    } catch (Exception e) {
      System.out.println("Error setting the session duration: " + e);
    }
  }

  /**
   * Customer identity: per-user tokens for API tools; a null value removes one.
   */
  @ReactMethod
  public void setAuthTokens(ReadableMap tokens) {
    try {
      Map<String, String> map = new HashMap<>();
      if (tokens != null) {
        ReadableMapKeySetIterator iterator = tokens.keySetIterator();
        while (iterator.hasNextKey()) {
          String name = iterator.nextKey();
          if (tokens.getType(name) == ReadableType.Null) {
            map.put(name, null);
          } else if (tokens.getType(name) == ReadableType.String) {
            map.put(name, tokens.getString(name));
          } else {
            System.out.println("Gleap: auth token \"" + name + "\" skipped: the value must be a string, or null to remove it.");
          }
        }
      }
      Gleap.getInstance().setAuthTokens(map);
    } catch (Exception e) {
      System.out.println("Error setting auth tokens: " + e);
    }
  }

  /**
   * Customer identity: the JS provider answers each userJwtRequested event with
   * userJwtProviderResult. The native SDK keeps the rules (one call at a time,
   * 10 s timeout, 30 s pause after a failure).
   */
  @ReactMethod
  public void setUserJwtProviderEnabled(boolean enabled) {
    try {
      if (!enabled) {
        Gleap.getInstance().setUserJwtProvider(null);
        clearPendingUserJwtRequests();
        return;
      }
      Gleap.getInstance().setUserJwtProvider(new GleapUserJwtProvider() {
        @Override
        public void fetchToken(Callback callback) {
          if (callback == null) {
            return;
          }
          String requestId = null;
          try {
            if (invalidated) {
              callback.onToken(null);
              return;
            }
            requestId = UUID.randomUUID().toString();
            if (pendingUserJwtRequests.size() >= USER_JWT_PENDING_MAX) {
              clearPendingUserJwtRequests();
            }
            pendingUserJwtRequests.put(requestId, callback);
            final String scheduledId = requestId;
            userJwtHandler.postDelayed(new Runnable() {
              @Override
              public void run() {
                pendingUserJwtRequests.remove(scheduledId);
              }
            }, USER_JWT_REQUEST_FORGET_MS);
            JSONObject eventData = new JSONObject();
            eventData.put("requestId", requestId);
            if (!emitToJs("userJwtRequested", eventData.toString())) {
              GleapUserJwtProvider.Callback pending = pendingUserJwtRequests.remove(requestId);
              if (pending != null) {
                pending.onToken(null);
              }
            }
          } catch (Exception e) {
            GleapUserJwtProvider.Callback pending = requestId != null
              ? pendingUserJwtRequests.remove(requestId)
              : callback;
            if (pending != null) {
              pending.onToken(null);
            }
          }
        }
      });
    } catch (Exception e) {
      System.out.println("Error setting the user JWT provider: " + e);
    }
  }

  @ReactMethod
  public void userJwtProviderResult(String requestId, @Nullable String token) {
    try {
      if (requestId == null) {
        return;
      }
      GleapUserJwtProvider.Callback callback = pendingUserJwtRequests.remove(requestId);
      if (callback != null) {
        callback.onToken(token != null && !token.isEmpty() ? token : null);
      }
    } catch (Exception e) {
      System.out.println("Error passing the user JWT: " + e);
    }
  }

  /**
   * Resolves a pending agent tool execution with the handler's result.
   */
  @ReactMethod
  public void sendAgentToolResult(String executionId, String result) {
    try {
      if (executionId == null) {
        return;
      }
      GleapAgentToolResultCallback callback = pendingAgentToolExecutions.remove(executionId);
      if (callback != null) {
        callback.onResult(result);
      }
    } catch (Exception e) {
      System.out.println("Error sending agent tool result: " + e);
    }
  }

  /**
   * Set the value for a ticket attribute with key.
   *
   * @param value The value you want to add
   * @param key   The key of the attribute
   * @author Gleap
   */
  @ReactMethod
  public void setTicketAttribute(String key, String value) {
    Gleap.getInstance().setTicketAttribute(key, value);
  }

  /**
   * Unset the value for a ticket attribute with key.
   *
   * @param key The key of the attribute
   * @author Gleap
   */
  @ReactMethod
  public void unsetTicketAttribute(String key) {
    Gleap.getInstance().unsetTicketAttribute(key);
  }

  /**
   * Clears all ticket attributes.
   *
   * @author Gleap
   */
  @ReactMethod
  public void clearTicketAttributes() {
    Gleap.getInstance().clearTicketAttributes();
  }

  /**
   * Removes one key from existing custom data.
   *
   * @param key The key of the attribute
   * @author Gleap
   */
  @ReactMethod
  public void removeCustomDataForKey(String key) {
    Gleap.getInstance().removeCustomDataForKey(key);
  }

  /**
   * Sets an array of activation methods.
   *
   * @param activationMethods Array of activation methods.
   * @author Gleap
   */
  @ReactMethod
  public void setActivationMethods(ReadableArray activationMethods) {
    try {
      ArrayList<GleapActivationMethod> internalActivationMethods = new ArrayList<>();
      if (activationMethods != null) {
        for (int i = 0; i < activationMethods.size(); i++) {
          if (activationMethods.getType(i) != ReadableType.String) {
            continue;
          }
          String method = activationMethods.getString(i);
          if (method == null) {
            continue;
          }
          if (method.equalsIgnoreCase("SHAKE")) {
            internalActivationMethods.add(GleapActivationMethod.SHAKE);
          } else if (method.equalsIgnoreCase("SCREENSHOT")) {
            internalActivationMethods.add(GleapActivationMethod.SCREENSHOT);
          }
        }
      }
      if (Gleap.getInstance() != null) {
        Gleap.getInstance().setActivationMethods(
          internalActivationMethods.toArray(new GleapActivationMethod[internalActivationMethods.size()]));
      }
    } catch (Exception ex) {
      System.out.println(ex);
    }
  }

  /**
   * Clears all custom data.
   */
  @ReactMethod
  public void clearCustomData() {
    Gleap.getInstance().clearCustomData();
  }

  /**
   * Replaces the network log collected by the JS interceptor (fetch and
   * XMLHttpRequest). The entries are passed on as given (ISO dates, any
   * method, failed requests without a status); the native SDK merges them
   * with its own logs and redacts them when a report is built.
   *
   * @param networkLog JSON array of network log entries collected by rn
   */
  @ReactMethod
  public void attachNetworkLog(String networkLog) {
    try {
      Gleap.getInstance().attachNetworkLogs(new JSONArray(networkLog));
    } catch (Exception | LinkageError ex) {
      System.out.println(ex);
    }
  }

  private static String[] readableArrayToStringArray(@Nullable ReadableArray array) {
    if (array == null) {
      return new String[0];
    }
    ArrayList<String> list = new ArrayList<>(array.size());
    for (int i = 0; i < array.size(); i++) {
      if (array.getType(i) == ReadableType.String) {
        String item = array.getString(i);
        if (item != null) {
          list.add(item);
        }
      }
    }
    return list.toArray(new String[0]);
  }

  /**
   * Manually sets the network log blacklist.
   *
   * @param networkLogBlacklist Array of urls to blacklist from network logs.
   */
  @ReactMethod
  public void setNetworkLogsBlacklist(ReadableArray networkLogBlacklist) {
    try {
      Gleap.getInstance().setNetworkLogsBlacklist(readableArrayToStringArray(networkLogBlacklist));
    } catch (Exception ex) {
      System.out.println(ex);
    }
  }

  /**
   * Manually sets the network log props to ignore.
   *
   * @param networkLogPropsToIgnore Array of props to ignore from network logs.
   */
  @ReactMethod
  public void setNetworkLogPropsToIgnore(ReadableArray networkLogPropsToIgnore) {
    try {
      Gleap.getInstance().setNetworkLogPropsToIgnore(readableArrayToStringArray(networkLogPropsToIgnore));
    } catch (Exception ex) {
      System.out.println(ex);
    }
  }

  /**
   * Manually sets the env data props to ignore. Each call replaces the
   * previous list; an empty array resets it.
   *
   * @param envDataPropsToIgnore Array of env data keys to remove from tickets.
   */
  @ReactMethod
  public void setEnvDataPropsToIgnore(ReadableArray envDataPropsToIgnore) {
    try {
      Gleap.getInstance().setEnvDataPropsToIgnore(readableArrayToStringArray(envDataPropsToIgnore));
    } catch (Exception ex) {
      System.out.println(ex);
    }
  }

  /**
   * Set tags to send with feedback items.
   *
   * @param tags Tags to use send with feedback items.
   */
  @ReactMethod
  public void setTags(ReadableArray tags) {
    try {
      Gleap.getInstance().setTags(readableArrayToStringArray(tags));
    } catch (Exception ex) {
      System.out.println(ex);
    }
  }

  /**
   * Logs a custom event with data
   *
   * @param name Name of the event
   * @param data Data passed with the event.
   * @author Gleap
   */
  @ReactMethod
  void trackEvent(String name, ReadableMap data) {
    JSONObject jsonObject = null;
    try {
      jsonObject = GleapUtil.convertMapToJson(data);
      Gleap.getInstance().trackEvent(name, jsonObject);
    } catch (Exception e) {
      e.printStackTrace();
    }
  }

  /**
   * Attaches a file to the bug report
   *
   * @param base64file Base64-encoded file contents (with optional data URI prefix).
   * @param fileName   The attachment file name.
   * @author Gleap
   */
  @ReactMethod
  public void addAttachment(String base64file, String fileName) {
    try {
      if (base64file == null || base64file.isEmpty() || fileName == null || fileName.trim().isEmpty()) {
        return;
      }

      String mimetype = extractMimeType(base64file);
      String[] splitted = mimetype.split("/");
      String fileNameConcated = fileName.trim();
      if (splitted.length == 2 && !fileNameConcated.contains(".")) {
        fileNameConcated += "." + splitted[1];
      }

      if (!checkAllowedEndings(fileNameConcated)) {
        return;
      }

      File cacheDir = getReactApplicationContext().getCacheDir();
      if (cacheDir == null) {
        return;
      }
      File canonicalCacheDir = cacheDir.getCanonicalFile();
      File file = new File(canonicalCacheDir, fileNameConcated).getCanonicalFile();
      String cachePrefix = canonicalCacheDir.getPath();
      if (!cachePrefix.endsWith(File.separator)) {
        cachePrefix += File.separator;
      }
      if (!file.getPath().startsWith(cachePrefix) || !canonicalCacheDir.equals(file.getParentFile())) {
        System.err.println("Gleap: Invalid attachment file name.");
        return;
      }

      String[] splittedBase64File = base64file.split(",", 2);
      String encodedPayload = splittedBase64File.length == 2 ? splittedBase64File[1] : splittedBase64File[0];
      byte[] data = Base64.decode(encodedPayload, Base64.DEFAULT);

      try (OutputStream stream = new FileOutputStream(file)) {
        stream.write(data);
      }

      if (file.exists()) {
        Gleap.getInstance().addAttachment(file);
      } else {
        System.err.println("Gleap: The file is not existing.");
      }
    } catch (Exception e) {
      e.printStackTrace();
    }
  }

  /**
   * Clear all added attachments
   */
  @ReactMethod
  public void removeAllAttachments() {
    Gleap.getInstance().removeAllAttachments();
  }

  /**
   * Extract the MIME type from a base64 string
   *
   * @param encoded Base64 string
   * @return MIME type string
   */
  private String extractMimeType(final String encoded) {
    final Pattern mime = Pattern.compile("^data:([a-zA-Z0-9]+/[a-zA-Z0-9]+).*,.*");
    final Matcher matcher = mime.matcher(encoded);
    if (!matcher.find()) {
      return "";
    }
    String group = matcher.group(1);
    return group != null ? group.toLowerCase(Locale.ROOT) : "";
  }

  @ReactMethod
  public void disableConsoleLog() {
    Gleap.getInstance().disableConsoleLog();
  }
  
  @ReactMethod
  public void log(String msg) {
    Gleap.getInstance().log(msg);
  }

  @ReactMethod
  public void logWithLogLevel(String msg, String logLevel) {
    try {
      if (msg == null) {
        return;
      }
      GleapLogLevel ll;
      if ("WARNING".equals(logLevel)) {
        ll = GleapLogLevel.WARNING;
      } else if ("ERROR".equals(logLevel)) {
        ll = GleapLogLevel.ERROR;
      } else {
        ll = GleapLogLevel.INFO;
      }
      Gleap.getInstance().log(msg, ll);
    } catch (Exception ex) {
      System.out.println(ex);
    }
  }

  @ReactMethod
  public void showSurvey(String surveyId, String format) {
    try {
      if (surveyId == null) {
        return;
      }
      SurveyType surveyFormat = "survey_full".equals(format)
        ? SurveyType.SURVEY_FULL
        : SurveyType.SURVEY;
      Gleap.getInstance().showSurvey(surveyId, surveyFormat);
    } catch (Exception ex) {
      System.out.println(ex);
    }
  }

  @ReactMethod
  public void openConversations(Boolean showBackButton) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            Gleap.getInstance().openConversations(showBackButton);
          }
        });
    } catch (NoUiThreadException e) {
    }
  }

  @ReactMethod
  public void openConversation(String shareToken) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            Gleap.getInstance().openConversation(shareToken);
          }
        });
    } catch (NoUiThreadException e) {
    }
  }

  @ReactMethod
  public void handlePushNotification(ReadableMap notificationData) {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            JSONObject jsonObject = GleapUtil.convertMapToJson(notificationData);
            Gleap.getInstance().handlePushNotification(jsonObject);
          } catch (Exception ignore) {
          }
        }
      });
  }

  @ReactMethod
  public void startConversation(Boolean showBackButton) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            Gleap.getInstance().startConversation(showBackButton);
          }
        });
    } catch (NoUiThreadException e) {
    }
  }

  @ReactMethod
  public void openNews(Boolean showBackButton) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            Gleap.getInstance().openNews(showBackButton);
          }
        });
    } catch (NoUiThreadException e) {
    }
  }

  @ReactMethod
  public void startBot(String botId, Boolean showBackButton) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            Gleap.getInstance().startBot(botId, showBackButton);
          }
        });
    } catch (NoUiThreadException e) {
    }
  }

  @ReactMethod
  public void openChecklists(Boolean showBackButton) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            Gleap.getInstance().openChecklists(showBackButton);
          }
        });
    } catch (NoUiThreadException e) {
    }
  }

  @ReactMethod
  public void openChecklist(String checklistId, Boolean showBackButton) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            Gleap.getInstance().openChecklist(checklistId, showBackButton);
          }
        });
    } catch (NoUiThreadException e) {
    }
  }

  @ReactMethod
  public void startChecklist(String outboundId, Boolean showBackButton) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            Gleap.getInstance().startChecklist(outboundId, showBackButton);
          }
        });
    } catch (NoUiThreadException e) {
    }
  }

  @ReactMethod
  public void setDisableInAppNotifications(Boolean disableInAppNotifications) {
    UiThreadUtil.runOnUiThread(
      new Runnable() {
        @Override
        public void run() {
          try {
            Gleap.getInstance().setDisableInAppNotifications(Boolean.TRUE.equals(disableInAppNotifications));
          } catch (Exception ex) {
            System.out.println(ex);
          }
        }
      });
  }

  /**
   * Disables (true) or re-enables (false) collecting env data. When disabled,
   * tickets are sent with an empty metaData object.
   *
   * @param disableEnvData Whether env data collection is disabled.
   */
  @ReactMethod
  public void setDisableEnvData(Boolean disableEnvData) {
    // Only sets a flag, so no Activity is needed: an opt-out made before the
    // first screen must not be dropped.
    try {
      Gleap.getInstance().setDisableEnvData(Boolean.TRUE.equals(disableEnvData));
    } catch (Exception e) {
      System.out.println(e);
    }
  }

  /**
   * Sets the color scheme of the widget ("auto", "light" or "dark"). "auto"
   * follows the device appearance. Null colors fall back to the dashboard
   * setting / the SDK defaults.
   *
   * @param colorScheme          The color scheme.
   * @param lightBackgroundColor Background (#rrggbb) used in light mode.
   * @param darkBackgroundColor  Background (#rrggbb) used in dark mode.
   */
  @ReactMethod
  public void setColorScheme(String colorScheme, @Nullable String lightBackgroundColor, @Nullable String darkBackgroundColor) {
    // Only sets the scheme, so no Activity is needed: a call made before the
    // first screen must not be dropped.
    try {
      Gleap.getInstance().setColorScheme(colorScheme, lightBackgroundColor, darkBackgroundColor);
    } catch (Exception e) {
      System.out.println(e);
    }
  }

  /**
   * Enables or disables screenshots and screen recordings for capture requests. Only sets a
   * flag, so no Activity is needed.
   *
   * @param enabled false to turn in-app screenshots and recordings off.
   */
  @ReactMethod
  public void setCaptureEnabled(boolean enabled) {
    try {
      Gleap.getInstance().setCaptureEnabled(enabled);
    } catch (Exception | LinkageError ex) {
      System.out.println(ex);
    }
  }

  /**
   * Enables or disables sending the app's logs for capture requests. Only sets a flag, so no
   * Activity is needed.
   *
   * @param enabled false to never send logs for capture requests.
   */
  @ReactMethod
  public void setRemoteLogCollectionEnabled(boolean enabled) {
    try {
      Gleap.getInstance().setRemoteLogCollectionEnabled(enabled);
    } catch (Exception | LinkageError ex) {
      System.out.println(ex);
    }
  }

  /**
   * Called by JS once it listens for flushLogs. On Android the network log is recorded in JS and
   * handed over at most every 500 ms; before the native SDK collects the logs for a capture
   * request, it asks JS for the requests it still holds back and waits at most 500 ms.
   */
  @ReactMethod
  public void registerLogFlushHandler() {
    try {
      Gleap.getInstance().setLogFlushHandler(new GleapLogFlushHandler() {
        @Override
        public void onFlushRequested(Runnable done) {
          requestLogFlush(done);
        }
      });
    } catch (Exception | LinkageError ex) {
      System.out.println(ex);
    }
  }

  /**
   * JS handed over the network requests for the flush with this id: its attachNetworkLog call
   * came first and already ran on this queue.
   */
  @ReactMethod
  public void logsFlushed(String flushId) {
    finishLogFlush(flushId);
  }

  private void requestLogFlush(@Nullable Runnable done) {
    if (done == null) {
      return;
    }
    // Nobody answers in a destroyed JS context (a reloaded one registers its own handler).
    if (invalidated) {
      done.run();
      return;
    }
    String flushId = UUID.randomUUID().toString();
    pendingLogFlushes.put(flushId, done);
    if (!emitToJs("flushLogs", flushId)) {
      finishLogFlush(flushId);
    }
  }

  private void finishLogFlush(@Nullable String flushId) {
    if (flushId == null) {
      return;
    }
    Runnable done = pendingLogFlushes.remove(flushId);
    if (done != null) {
      try {
        done.run();
      } catch (Exception ignore) {
      }
    }
  }

  private void finishPendingLogFlushes() {
    for (String flushId : pendingLogFlushes.keySet()) {
      finishLogFlush(flushId);
    }
  }

  @ReactMethod
  public void openNewsArticle(String articleId, Boolean showBackButton) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            Gleap.getInstance().openNewsArticle(articleId, showBackButton);
          }
        });
    } catch (NoUiThreadException e) {
    }
  }

  @ReactMethod
  public void openFeatureRequests(Boolean showBackButton) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            Gleap.getInstance().openFeatureRequests(showBackButton);
          }
        });
    } catch (NoUiThreadException e) {
    }
  }

  @ReactMethod
  public void openHelpCenter(Boolean showBackButton) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            Gleap.getInstance().openHelpCenter(showBackButton);
          }
        });
    } catch (NoUiThreadException e) {
    }
  }

  @ReactMethod
  public void openHelpCenterCollection(String collectionId, Boolean showBackButton) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            Gleap.getInstance().openHelpCenterCollection(collectionId, showBackButton);
          }
        });
    } catch (NoUiThreadException e) {
    }
  }

  @ReactMethod
  public void openHelpCenterArticle(String articleId, Boolean showBackButton) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            Gleap.getInstance().openHelpCenterArticle(articleId, showBackButton);
          }
        });
    } catch (NoUiThreadException e) {
    }
  }

  @ReactMethod
  public void askAI(String question, Boolean showBackButton) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            Gleap.getInstance().askAI(question, showBackButton);
          }
        });
    } catch (NoUiThreadException e) {
    }
  }

  @ReactMethod
  public void searchHelpCenter(String term, Boolean showBackButton) {
    try {
      getActivitySafe().runOnUiThread(
        new Runnable() {
          @Override
          public void run() {
            Gleap.getInstance().searchHelpCenter(term, showBackButton);
          }
        });
    } catch (NoUiThreadException e) {
    }
  }

  private boolean checkAllowedEndings(@Nullable String fileName) {
    if (fileName == null) {
      return false;
    }
    int lastDot = fileName.lastIndexOf('.');
    if (lastDot <= 0 || lastDot == fileName.length() - 1) {
      return false;
    }
    String extension = fileName.substring(lastDot + 1).toLowerCase(Locale.ROOT);
    for (String type : ALLOWED_ATTACHMENT_TYPES) {
      if (type.equals(extension)) {
        return true;
      }
    }
    return false;
  }

  private void clearPendingAgentToolExecutions(String errorMessage) {
    for (String executionId : pendingAgentToolExecutions.keySet()) {
      GleapAgentToolResultCallback callback = pendingAgentToolExecutions.remove(executionId);
      if (callback != null) {
        try {
          callback.onResult(errorMessage);
        } catch (Exception ignore) {
        }
      }
    }
  }

  private void clearPendingUserJwtRequests() {
    for (String requestId : pendingUserJwtRequests.keySet()) {
      GleapUserJwtProvider.Callback callback = pendingUserJwtRequests.remove(requestId);
      if (callback != null) {
        try {
          callback.onToken(null);
        } catch (Exception ignore) {
        }
      }
    }
  }

  private void cleanupOnInvalidate() {
    invalidated = true;
    userJwtHandler.removeCallbacksAndMessages(null);
    finishPendingLogFlushes();
    clearPendingUserJwtRequests();
    clearPendingAgentToolExecutions("Tool execution failed: React Native bridge destroyed.");
    if (activeModule == this) {
      activeModule = null;
      try {
        Gleap gleap = Gleap.getInstance();
        if (gleap != null) {
          gleap.setGetActivityCallback(null);
          gleap.setConfigLoadedCallback(null);
          gleap.setInitializedCallback(null);
          gleap.setWidgetOpenedCallback(null);
          gleap.setWidgetClosedCallback(null);
          gleap.setAiToolExecutedCallback(null);
          gleap.setOutboundSentCallback(null);
          gleap.setFeedbackSentCallback(null);
          gleap.setFeedbackSendingFailedCallback(null);
          gleap.setNotificationUnreadCountUpdatedCallback(null);
          gleap.setBannerHeightChangedCallback(null);
          gleap.registerCustomAction(null);
          gleap.setFeedbackFlowStartedCallback(null);
          gleap.setRegisterPushMessageGroupCallback(null);
          gleap.setUnRegisterPushMessageGroupCallback(null);
          gleap.setLogFlushHandler(null);
          gleap.setUserJwtProvider(null);
        }
      } catch (Exception | LinkageError ignore) {
      }
    }
  }

  @Override
  public void onCatalystInstanceDestroy() {
    cleanupOnInvalidate();
    super.onCatalystInstanceDestroy();
  }

  @Override
  public void invalidate() {
    cleanupOnInvalidate();
    super.invalidate();
  }


  private Activity getActivitySafe() throws NoUiThreadException {
    Activity activity = getCurrentActivity();
    if (activity == null) {
      throw new NoUiThreadException();
    }
    return activity;
  }
}
