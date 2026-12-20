#import "Gleapsdk.h"

#import <React/RCTEventDispatcher.h>
#import <React/RCTLog.h>
#import <React/RCTUtils.h>

static NSString *const RCTShowDevMenuNotification = @"RCTShowDevMenuNotification";

#if !RCT_DEV

@implementation UIWindow (RNShakeEvent)

- (void)handleShakeEvent:(UIEventSubtype)motion withEvent:(UIEvent *)event
{
    if (event.subtype == UIEventSubtypeMotionShake) {
        [[NSNotificationCenter defaultCenter] postNotificationName: RCTShowDevMenuNotification object:nil];
    }
    // Call through to the original UIWindow -motionEnded:withEvent: implementation (swizzled).
    [self handleShakeEvent:motion withEvent:event];
}

@end

#endif

static const NSUInteger kGleapAgentToolPendingMax = 32;
static const NSTimeInterval kGleapAgentToolTimeoutSeconds = 60.0;
static const NSUInteger kGleapUserJwtPendingMax = 16;
static const NSTimeInterval kGleapUserJwtTimeoutSeconds = 15.0;

static void GleapRunOnMainQueue(dispatch_block_t block) {
    if ([NSThread isMainThread]) {
        block();
    } else {
        dispatch_async(dispatch_get_main_queue(), block);
    }
}

static NSString * _Nullable GleapStringValue(NSDictionary *dict, NSString *key) {
    id value = [dict objectForKey:key];
    if ([value isKindOfClass:[NSString class]]) {
        return (NSString *)value;
    }
    return nil;
}

static NSNumber * _Nullable GleapNumberValue(NSDictionary *dict, NSString *key) {
    id value = [dict objectForKey:key];
    if ([value isKindOfClass:[NSNumber class]]) {
        return (NSNumber *)value;
    }
    return nil;
}

static GleapUserProperty *GleapBuildUserProperty(NSDictionary * _Nullable userProperties) {
    GleapUserProperty *userProperty = [[GleapUserProperty alloc] init];
    if (![userProperties isKindOfClass:[NSDictionary class]]) {
        return userProperty;
    }
    NSString *name = GleapStringValue(userProperties, @"name");
    if (name != nil) {
        userProperty.name = name;
    }
    NSString *email = GleapStringValue(userProperties, @"email");
    if (email != nil) {
        userProperty.email = email;
    }
    NSString *phone = GleapStringValue(userProperties, @"phone");
    if (phone != nil) {
        userProperty.phone = phone;
    }
    NSNumber *value = GleapNumberValue(userProperties, @"value");
    if (value != nil) {
        userProperty.value = value;
    }
    NSNumber *sla = GleapNumberValue(userProperties, @"sla");
    if (sla != nil) {
        userProperty.sla = sla;
    }
    NSString *plan = GleapStringValue(userProperties, @"plan");
    if (plan != nil) {
        userProperty.plan = plan;
    }
    NSString *companyName = GleapStringValue(userProperties, @"companyName");
    if (companyName != nil) {
        userProperty.companyName = companyName;
    }
    NSString *companyId = GleapStringValue(userProperties, @"companyId");
    if (companyId != nil) {
        userProperty.companyId = companyId;
    }
    NSString *avatar = GleapStringValue(userProperties, @"avatar");
    if (avatar != nil) {
        userProperty.avatar = avatar;
    }
    id customData = [userProperties objectForKey:@"customData"];
    if ([customData isKindOfClass:[NSDictionary class]]) {
        userProperty.customData = (NSDictionary *)customData;
    }
    return userProperty;
}

// The Project ID (formerly the SDK key). Native iOS SDK 19.5.0+ has initializeWithProjectId:
// (initializeWithToken: is deprecated there); 19.4.0 only has initializeWithToken:, which takes the
// same value. Looked up at runtime so this builds and runs against both.
static void GleapInitializeWithProjectId(NSString *projectId) {
    SEL projectIdSelector = NSSelectorFromString(@"initializeWithProjectId:");
    if ([Gleap respondsToSelector:projectIdSelector]) {
        void (*initializeWithProjectId)(id, SEL, NSString *) =
            (void (*)(id, SEL, NSString *))[Gleap methodForSelector:projectIdSelector];
        initializeWithProjectId([Gleap class], projectIdSelector, projectId);
        return;
    }
    SEL tokenSelector = NSSelectorFromString(@"initializeWithToken:");
    void (*initializeWithToken)(id, SEL, NSString *) =
        (void (*)(id, SEL, NSString *))[Gleap methodForSelector:tokenSelector];
    initializeWithToken([Gleap class], tokenSelector, projectId);
}

@implementation Gleapsdk
{
    BOOL _hasListeners;
    NSMutableDictionary<NSString *, GleapAgentToolCompletion> *_pendingAgentToolExecutions;
    // setUserJwtProvider: the native SDK's token requests waiting for the JS provider.
    NSMutableDictionary<NSString *, void (^)(NSString * _Nullable)> *_pendingUserJwtRequests;
    id<NSObject> _shakeObserver;
    id<NSObject> _screenshotObserver;
}

RCT_EXPORT_MODULE()

- (void)failPendingAgentToolExecutionsWithMessage:(NSString *)message {
    if (_pendingAgentToolExecutions == nil || _pendingAgentToolExecutions.count == 0) {
        return;
    }
    NSArray<GleapAgentToolCompletion> *callbacks = [_pendingAgentToolExecutions allValues];
    [_pendingAgentToolExecutions removeAllObjects];
    for (GleapAgentToolCompletion completion in callbacks) {
        completion(message);
    }
}

- (void)clearPendingUserJwtRequests {
    if (_pendingUserJwtRequests == nil || _pendingUserJwtRequests.count == 0) {
        return;
    }
    NSArray<void (^)(NSString * _Nullable)> *callbacks = [_pendingUserJwtRequests allValues];
    [_pendingUserJwtRequests removeAllObjects];
    for (void (^completion)(NSString * _Nullable) in callbacks) {
        completion(nil);
    }
}

- (void)removeNotificationObservers {
    if (_shakeObserver != nil) {
        [[NSNotificationCenter defaultCenter] removeObserver:_shakeObserver];
        _shakeObserver = nil;
    }
    if (_screenshotObserver != nil) {
        [[NSNotificationCenter defaultCenter] removeObserver:_screenshotObserver];
        _screenshotObserver = nil;
    }
}

- (void)invalidate {
    [super invalidate];
    GleapRunOnMainQueue(^{
        self->_hasListeners = NO;
        [self removeNotificationObservers];
        [self failPendingAgentToolExecutionsWithMessage:@"Tool execution failed: React Native bridge invalidated."];
        [self clearPendingUserJwtRequests];
    });
}

- (void)initSDK {
    Gleap.sharedInstance.delegate = self;
    [Gleap setApplicationType: REACTNATIVE];
}

// projectId: the Project ID (formerly "SDK key"); see GleapInitializeWithProjectId.
RCT_EXPORT_METHOD(initialize:(NSString *)projectId)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [self initSDK];
        [Gleap setAutoActivationMethodsDisabled];
        GleapInitializeWithProjectId(projectId);
        [Gleap trackEvent: @"pageView" withData: @{
            @"page": @"MainPage"
        }];
    });
}

- (void)configLoaded:(NSDictionary *)config {
    GleapRunOnMainQueue(^{
        // Swizzle UIWindow -motionEnded:withEvent: once per process: swapping twice would undo it.
        #if !RCT_DEV
        static dispatch_once_t gleapShakeSwizzleOnce;
        dispatch_once(&gleapShakeSwizzleOnce, ^{
            RCTSwapInstanceMethods([UIWindow class], @selector(motionEnded:withEvent:), @selector(handleShakeEvent:withEvent:));
        });
        #endif

        // Register block observers once per module instance and keep their tokens for cleanup.
        if (self->_shakeObserver == nil) {
            self->_shakeObserver = [[NSNotificationCenter defaultCenter] addObserverForName:RCTShowDevMenuNotification
                                                                                     object:nil
                                                                                      queue:[NSOperationQueue mainQueue]
                                                                                 usingBlock:^(__unused NSNotification *note) {
                if ([Gleap isActivationMethodActive:SHAKE]) {
                    [Gleap open];
                }
            }];
        }

        if (self->_screenshotObserver == nil) {
            self->_screenshotObserver = [[NSNotificationCenter defaultCenter] addObserverForName:UIApplicationUserDidTakeScreenshotNotification
                                                                                          object:nil
                                                                                           queue:[NSOperationQueue mainQueue]
                                                                                      usingBlock:^(__unused NSNotification *note) {
                if ([Gleap isActivationMethodActive:SCREENSHOT]) {
                    [Gleap open];
                }
            }];
        }

        if ([config isKindOfClass:[NSDictionary class]] && [Gleap getActivationMethods].count == 0) {
            NSMutableArray *activationMethods = [[NSMutableArray alloc] init];
            id shakeVal = [config objectForKey:@"activationMethodShake"];
            if ([shakeVal respondsToSelector:@selector(boolValue)] && [shakeVal boolValue]) {
                [activationMethods addObject:@(SHAKE)];
            }
            id screenshotVal = [config objectForKey:@"activationMethodScreenshotGesture"];
            if ([screenshotVal respondsToSelector:@selector(boolValue)] && [screenshotVal boolValue]) {
                [activationMethods addObject:@(SCREENSHOT)];
            }

            [Gleap setActivationMethods:activationMethods];
        }

        if (self->_hasListeners) {
            [self sendEventWithName:@"configLoaded" body:config ?: @{}];
        }
    });
}

- (void)initialized {
    GleapRunOnMainQueue(^{
        if (self->_hasListeners) {
            [self sendEventWithName:@"initialized" body:@{}];
        }
    });
}

- (void)notificationCountUpdated:(int)count {
    GleapRunOnMainQueue(^{
        if (self->_hasListeners) {
            [self sendEventWithName:@"notificationCountUpdated" body:@(count)];
        }
    });
}

- (void)bannerHeightChanged:(CGFloat)height {
    GleapRunOnMainQueue(^{
        if (self->_hasListeners) {
            [self sendEventWithName:@"bannerHeightChanged" body:@(height)];
        }
    });
}

// GleapDelegate declares feedbackSendingFailed: with the error data; the SDK never calls a
// variant without it.
- (void)feedbackSendingFailed:(NSDictionary *)data {
    GleapRunOnMainQueue(^{
        if (self->_hasListeners) {
            [self sendEventWithName:@"feedbackSendingFailed" body:data ?: @{}];
        }
    });
}

- (void)widgetOpened {
    GleapRunOnMainQueue(^{
        if (self->_hasListeners) {
            [self sendEventWithName:@"widgetOpened" body:@{}];
        }
    });
}

- (void)widgetClosed {
    GleapRunOnMainQueue(^{
        if (self->_hasListeners) {
            [self sendEventWithName:@"widgetClosed" body:@{}];
        }
    });
}

- (void)registerPushMessageGroup:(NSString *)pushMessageGroup {
    GleapRunOnMainQueue(^{
        if (self->_hasListeners) {
            [self sendEventWithName:@"registerPushMessageGroup" body:pushMessageGroup ?: @""];
        }
    });
}

- (void)unregisterPushMessageGroup:(NSString *)pushMessageGroup {
    GleapRunOnMainQueue(^{
        if (self->_hasListeners) {
            [self sendEventWithName:@"unregisterPushMessageGroup" body:pushMessageGroup ?: @""];
        }
    });
}

- (void)onToolExecution:(NSDictionary *)toolExecution {
    GleapRunOnMainQueue(^{
        if (self->_hasListeners) {
            [self sendEventWithName:@"toolExecution" body:toolExecution ?: @{}];
        }
    });
}

- (void)feedbackSent:(NSDictionary *)data {
    GleapRunOnMainQueue(^{
        if (self->_hasListeners) {
            [self sendEventWithName:@"feedbackSent" body:data ?: @{}];
        }
    });
}

- (void)outboundSent:(NSDictionary *)data {
    GleapRunOnMainQueue(^{
        if (self->_hasListeners) {
            [self sendEventWithName:@"outboundSent" body:data ?: @{}];
        }
    });
}

- (void)customActionCalled:(NSString *)customAction withShareToken:(NSString *)shareToken {
    GleapRunOnMainQueue(^{
        if (!self->_hasListeners) {
            return;
        }
        [self sendEventWithName:@"customActionTriggered"
            body:@{
                @"name":       [customAction isKindOfClass:[NSString class]] ? customAction : @"",
                @"shareToken": [shareToken isKindOfClass:[NSString class]] ? shareToken : @""
            }
        ];
    });
}

- (void)feedbackFlowStarted:(NSDictionary *)feedbackAction {
    GleapRunOnMainQueue(^{
        if (self->_hasListeners) {
            [self sendEventWithName:@"feedbackFlowStarted" body:feedbackAction ?: @{}];
        }
    });
}

- (void)startObserving
{
    GleapRunOnMainQueue(^{
        self->_hasListeners = YES;
    });
}

- (void)stopObserving
{
    GleapRunOnMainQueue(^{
        self->_hasListeners = NO;
    });
}

- (NSArray<NSString *> *)supportedEvents {
    return @[@"feedbackSent", @"outboundSent", @"toolExecution", @"agentToolExecution", @"feedbackSendingFailed", @"notificationCountUpdated", @"bannerHeightChanged", @"initialized", @"configLoaded", @"customActionTriggered", @"feedbackFlowStarted", @"widgetOpened", @"widgetClosed", @"registerPushMessageGroup", @"unregisterPushMessageGroup", @"userJwtRequested"];
}

RCT_EXPORT_METHOD(sendSilentCrashReport:(NSString *)description andSeverity:(NSString *)severity)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        GleapBugSeverity prio = MEDIUM;
        if ([severity isKindOfClass:[NSString class]]) {
            if ([severity isEqualToString:@"LOW"]) {
                prio = LOW;
            } else if ([severity isEqualToString:@"HIGH"]) {
                prio = HIGH;
            }
        }
        
        [Gleap sendSilentCrashReportWith: description andSeverity: prio andDataExclusion: nil andCompletion:^(bool success) {}];
    });
}

RCT_EXPORT_METHOD(sendSilentCrashReportWithExcludeData:(NSString *)description andSeverity:(NSString *)severity andExcludeData:(NSDictionary *)excludeData)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        GleapBugSeverity prio = MEDIUM;
        if ([severity isKindOfClass:[NSString class]]) {
            if ([severity isEqualToString:@"LOW"]) {
                prio = LOW;
            } else if ([severity isEqualToString:@"HIGH"]) {
                prio = HIGH;
            }
        }
        NSDictionary *safeExcludeData = [excludeData isKindOfClass:[NSDictionary class]] ? excludeData : nil;
        [Gleap sendSilentCrashReportWith: description andSeverity: prio andDataExclusion: safeExcludeData andCompletion:^(bool success) {}];
    });
}

RCT_EXPORT_METHOD(attachNetworkLog:(NSArray *)networkLogs)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        if (![networkLogs isKindOfClass:[NSArray class]]) {
            return;
        }
        [Gleap attachExternalData: @{ @"networkLogs": networkLogs }];
    });
}

// The native SDK logs every NSURLSession request (React Native's networking
// included) while recording, so network logging on iOS is native only.
RCT_EXPORT_METHOD(startNetworkRecording)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap startNetworkRecording];
    });
}

RCT_EXPORT_METHOD(stopNetworkRecording)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap stopNetworkRecording];
    });
}

RCT_EXPORT_METHOD(setTags:(NSArray *)tags)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setTags: tags];
    });
}

RCT_EXPORT_METHOD(setNetworkLogsBlacklist:(NSArray *)networkLogBlacklist)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setNetworkLogsBlacklist: networkLogBlacklist];
    });
}

RCT_EXPORT_METHOD(setNetworkLogPropsToIgnore:(NSArray *)networkLogPropsToIgnore)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setNetworkLogPropsToIgnore: networkLogPropsToIgnore];
    });
}

RCT_EXPORT_METHOD(setEnvDataPropsToIgnore:(NSArray *)envDataPropsToIgnore)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setEnvDataPropsToIgnore: envDataPropsToIgnore];
    });
}

RCT_EXPORT_METHOD(setActivationMethods:(NSArray *)activationMethods)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        NSMutableArray *internalActivationMethods = [[NSMutableArray alloc] init];
        if ([activationMethods isKindOfClass:[NSArray class]]) {
            for (id item in activationMethods) {
                if (![item isKindOfClass:[NSString class]]) {
                    continue;
                }
                if ([item caseInsensitiveCompare:@"SHAKE"] == NSOrderedSame) {
                    [internalActivationMethods addObject:@(SHAKE)];
                } else if ([item caseInsensitiveCompare:@"SCREENSHOT"] == NSOrderedSame) {
                    [internalActivationMethods addObject:@(SCREENSHOT)];
                }
            }
        }
        
        [Gleap setActivationMethods: internalActivationMethods];
    });
}

RCT_EXPORT_METHOD(startBot:(NSString *)botId andShowBackButton:(BOOL)showBackButton)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap startBot: botId showBackButton: showBackButton];
    });
}

RCT_EXPORT_METHOD(openConversations:(BOOL)showBackButton)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap openConversations: showBackButton];
    });
}

RCT_EXPORT_METHOD(openConversation:(NSString *)shareToken)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap openConversation: shareToken];
    });
}

RCT_EXPORT_METHOD(handlePushNotification:(NSDictionary *)notificationData)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap handlePushNotification: notificationData];
    });
}

RCT_EXPORT_METHOD(startConversation:(BOOL)showBackButton)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap startConversation: showBackButton];
    });
}

RCT_EXPORT_METHOD(startFeedbackFlow:(NSString *)feedbackFlow andShowBackButton:(BOOL)showBackButton)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap startFeedbackFlow: feedbackFlow showBackButton: showBackButton];
    });
}

RCT_EXPORT_METHOD(startClassicForm:(NSString *)formId andShowBackButton:(BOOL)showBackButton)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap startClassicForm: formId showBackButton: showBackButton];
    });
}

RCT_EXPORT_METHOD(showSurvey:(NSString *)surveyId andFormat:(NSString *)format)
{
    GleapSurveyFormat surveyFormat = SURVEY;
    if ([format isKindOfClass:[NSString class]] && [format isEqualToString:@"survey_full"]) {
        surveyFormat = SURVEY_FULL;
    }
    
    dispatch_async(dispatch_get_main_queue(), ^{
        if (![surveyId isKindOfClass:[NSString class]]) {
            return;
        }
        [Gleap showSurvey: surveyId andFormat: surveyFormat];
    });
}

RCT_EXPORT_METHOD(logWithLogLevel:(NSString *)message andLogLevel:(NSString *)logLevel)
{
    GleapLogLevel logLevelType = INFO;
    if ([logLevel isKindOfClass:[NSString class]]) {
        if ([logLevel isEqualToString:@"WARNING"]) {
            logLevelType = WARNING;
        } else if ([logLevel isEqualToString:@"ERROR"]) {
            logLevelType = ERROR;
        }
    }
    
    dispatch_async(dispatch_get_main_queue(), ^{
        if (![message isKindOfClass:[NSString class]]) {
            return;
        }
        [Gleap log: message withLogLevel: logLevelType];
    });
}

RCT_EXPORT_METHOD(log:(NSString *)message)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap log: message];
    });
}

RCT_EXPORT_METHOD(disableConsoleLog)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap disableConsoleLog];
    });
}

RCT_EXPORT_METHOD(enableDebugConsoleLog)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap enableDebugConsoleLog];
    });
}

RCT_EXPORT_METHOD(open)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap open];
    });
}

RCT_EXPORT_METHOD(setDisableInAppNotifications: (BOOL)disableInAppNotifications)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setDisableInAppNotifications: disableInAppNotifications];
    });
}

RCT_EXPORT_METHOD(setDisableEnvData: (BOOL)disableEnvData)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setDisableEnvData: disableEnvData];
    });
}

RCT_EXPORT_METHOD(setColorScheme:(NSString *)colorScheme lightBackgroundColor:(nullable NSString *)lightBackgroundColor darkBackgroundColor:(nullable NSString *)darkBackgroundColor)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setColorScheme: colorScheme lightBackgroundColor: lightBackgroundColor darkBackgroundColor: darkBackgroundColor];
    });
}

// Capture requests. No log flush handler on iOS: the native SDK records the network itself, so
// JS holds back no logs it would have to hand over first.
RCT_EXPORT_METHOD(setCaptureEnabled:(BOOL)enabled)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setCaptureEnabled: enabled];
    });
}

RCT_EXPORT_METHOD(setRemoteLogCollectionEnabled:(BOOL)enabled)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setRemoteLogCollectionEnabled: enabled];
    });
}

RCT_EXPORT_METHOD(openChecklists: (BOOL)showBackButton)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap openChecklists: showBackButton];
    });
}

RCT_EXPORT_METHOD(openChecklist: (NSString *)checklistId andShowBackButton:(BOOL)showBackButton)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap openChecklist: checklistId andShowBackButton: showBackButton];
    });
}

RCT_EXPORT_METHOD(startChecklist: (NSString *)outboundId andShowBackButton:(BOOL)showBackButton)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap startChecklist: outboundId andShowBackButton: showBackButton];
    });
}

RCT_EXPORT_METHOD(openNews: (BOOL)showBackButton)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap openNews: showBackButton];
    });
}

RCT_EXPORT_METHOD(openNewsArticle: (NSString *)articleId andShowBackButton:(BOOL)showBackButton)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap openNewsArticle: articleId andShowBackButton: showBackButton];
    });
}

RCT_EXPORT_METHOD(openHelpCenterCollection: (NSString *)collectionId andShowBackButton:(BOOL)showBackButton)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap openHelpCenterCollection: collectionId andShowBackButton: showBackButton];
    });
}

RCT_EXPORT_METHOD(openHelpCenterArticle: (NSString *)articleId andShowBackButton:(BOOL)showBackButton)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap openHelpCenterArticle: articleId andShowBackButton: showBackButton];
    });
}

RCT_EXPORT_METHOD(askAI: (NSString *)question andShowBackButton:(BOOL)showBackButton)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap askAI: question andShowBackButton: showBackButton];
    });
}

RCT_EXPORT_METHOD(searchHelpCenter: (NSString *)term andShowBackButton:(BOOL)showBackButton)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap searchHelpCenter: term andShowBackButton: showBackButton];
    });
}

RCT_EXPORT_METHOD(openHelpCenter: (BOOL)showBackButton)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap openHelpCenter: showBackButton];
    });
}

RCT_EXPORT_METHOD(openFeatureRequests: (BOOL)showBackButton)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap openFeatureRequests: showBackButton];
    });
}

RCT_EXPORT_METHOD(close)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap close];
    });
}

RCT_EXPORT_METHOD(setLanguage:(NSString *)language)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setLanguage: language];
    });
}

RCT_EXPORT_METHOD(setNotificationContainerOffset:(int)x y:(int)y)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setNotificationContainerOffsetX: x y: y];
    });
}

RCT_EXPORT_METHOD(clearIdentity)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap clearIdentity];
    });
}

RCT_EXPORT_METHOD(getIdentity:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        NSDictionary * userIdentity = [Gleap getIdentity];
        resolve(userIdentity);
    });
}

RCT_EXPORT_METHOD(getBannerHeight:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        resolve(@([Gleap bannerHeight]));
    });
}

RCT_EXPORT_METHOD(isOpened:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        resolve(@([Gleap isOpened]));
    });
}

RCT_EXPORT_METHOD(isUserIdentified:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        BOOL isUserIdentified = [Gleap isUserIdentified];
        resolve(@(isUserIdentified));
    });
}

RCT_EXPORT_METHOD(openProtectedFileFromUrl:(NSString *)url resolver:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        NSURL *protectedFileUrl = [url isKindOfClass:[NSString class]] ? [NSURL URLWithString: url] : nil;
        if (protectedFileUrl == nil) {
            resolve(@(NO));
            return;
        }
        resolve(@([Gleap openProtectedFileFromURL: protectedFileUrl]));
    });
}

RCT_EXPORT_METHOD(updateContact: (NSDictionary *)userProperties)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap updateContact: GleapBuildUserProperty(userProperties)];
    });
}

RCT_EXPORT_METHOD(identifyWithUserHash:(NSString *)userId withUserProperties: (NSDictionary *)userProperties andUserHash:(NSString *)userHash)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        if (![userId isKindOfClass:[NSString class]]) {
            return;
        }
        NSString *safeHash = [userHash isKindOfClass:[NSString class]] ? userHash : @"";
        [Gleap identifyContact: userId andData: GleapBuildUserProperty(userProperties) andUserHash: safeHash];
    });
}

RCT_EXPORT_METHOD(identify:(NSString *)userId withUserProperties: (NSDictionary *)userProperties)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        if (![userId isKindOfClass:[NSString class]]) {
            return;
        }
        [Gleap identifyContact: userId andData: GleapBuildUserProperty(userProperties)];
    });
}

RCT_EXPORT_METHOD(preFillForm:(NSDictionary *)formData)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap preFillForm: formData];
    });
}

RCT_EXPORT_METHOD(attachCustomData:(NSDictionary *)customData)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap attachCustomData: customData];
    });
}

RCT_EXPORT_METHOD(setTicketAttribute:(NSString *)key andValue:(NSString *)value)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setTicketAttributeWithKey: key value: value];
    });
}

RCT_EXPORT_METHOD(unsetTicketAttribute:(NSString *)key) {
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap unsetTicketAttributeWithKey: key];
    });
}

RCT_EXPORT_METHOD(clearTicketAttributes) {
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap clearTicketAttributes];
    });
}

RCT_EXPORT_METHOD(registerAgentTool:(NSString *)name) {
    if (![name isKindOfClass:[NSString class]] || name.length == 0) {
        return;
    }
    NSString *toolName = [name copy];
    dispatch_async(dispatch_get_main_queue(), ^{
        __weak Gleapsdk *weakSelf = self;
        [Gleap registerAgentTool:toolName handler:^(NSDictionary *params, GleapAgentToolCompletion completion) {
            GleapAgentToolCompletion completionCopy = [completion copy];
            GleapRunOnMainQueue(^{
                Gleapsdk *strongSelf = weakSelf;
                if (strongSelf == nil || !strongSelf->_hasListeners) {
                    if (completionCopy != nil) {
                        completionCopy(@"Tool execution failed: no listener attached.");
                    }
                    return;
                }

                if (strongSelf->_pendingAgentToolExecutions == nil) {
                    strongSelf->_pendingAgentToolExecutions = [[NSMutableDictionary alloc] init];
                }
                if (strongSelf->_pendingAgentToolExecutions.count >= kGleapAgentToolPendingMax) {
                    [strongSelf failPendingAgentToolExecutionsWithMessage:@"Tool execution cancelled: too many pending requests."];
                }

                NSString *executionId = [[NSUUID UUID] UUIDString];
                if (completionCopy != nil) {
                    [strongSelf->_pendingAgentToolExecutions setObject:completionCopy forKey:executionId];
                    __weak Gleapsdk *timeoutWeakSelf = strongSelf;
                    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(kGleapAgentToolTimeoutSeconds * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
                        Gleapsdk *timeoutSelf = timeoutWeakSelf;
                        if (timeoutSelf == nil || timeoutSelf->_pendingAgentToolExecutions == nil) {
                            return;
                        }
                        GleapAgentToolCompletion expired = [timeoutSelf->_pendingAgentToolExecutions objectForKey:executionId];
                        if (expired != nil) {
                            [timeoutSelf->_pendingAgentToolExecutions removeObjectForKey:executionId];
                            expired(@"Tool execution timed out.");
                        }
                    });
                }

                NSDictionary *safeParams = [params isKindOfClass:[NSDictionary class]] ? params : @{};
                [strongSelf sendEventWithName:@"agentToolExecution" body:@{
                    @"executionId": executionId,
                    @"name": toolName,
                    @"params": safeParams
                }];
            });
        }];
    });
}

RCT_EXPORT_METHOD(sendAgentToolResult:(NSString *)executionId result:(NSString *)result) {
    dispatch_async(dispatch_get_main_queue(), ^{
        if (![executionId isKindOfClass:[NSString class]] || self->_pendingAgentToolExecutions == nil) {
            return;
        }

        GleapAgentToolCompletion completion = [self->_pendingAgentToolExecutions objectForKey: executionId];
        if (completion != nil) {
            [self->_pendingAgentToolExecutions removeObjectForKey: executionId];
            completion([result isKindOfClass:[NSString class]] ? result : @"");
        }
    });
}

// Customer identity (setUserJwt, setUserJwtProvider, setAuthTokens).
RCT_EXPORT_METHOD(setUserJwt:(NSString *)token)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setUserJwt: token];
    });
}

RCT_EXPORT_METHOD(setSessionDuration:(double)milliseconds)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setSessionDuration: (NSInteger)milliseconds];
    });
}

RCT_EXPORT_METHOD(setAuthTokens:(NSDictionary *)tokens)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        // null from JS arrives as NSNull: it removes the token.
        [Gleap setAuthTokens: tokens ?: @{}];
    });
}

// The JS provider answers each `userJwtRequested` event with userJwtProviderResult. The native
// SDK keeps the rules (one call at a time, 10 s timeout, 30 s pause after a failure).
RCT_EXPORT_METHOD(setUserJwtProviderEnabled:(BOOL)enabled)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        if (!enabled) {
            [Gleap setUserJwtProvider:nil];
            [self clearPendingUserJwtRequests];
            return;
        }
        __weak Gleapsdk *weakSelf = self;
        [Gleap setUserJwtProvider:^(void (^completion)(NSString * _Nullable token)) {
            void (^completionCopy)(NSString * _Nullable) = [completion copy];
            GleapRunOnMainQueue(^{
                Gleapsdk *strongSelf = weakSelf;
                if (strongSelf == nil || !strongSelf->_hasListeners) {
                    if (completionCopy != nil) {
                        completionCopy(nil);
                    }
                    return;
                }
                if (strongSelf->_pendingUserJwtRequests == nil) {
                    strongSelf->_pendingUserJwtRequests = [[NSMutableDictionary alloc] init];
                }
                if (strongSelf->_pendingUserJwtRequests.count >= kGleapUserJwtPendingMax) {
                    [strongSelf clearPendingUserJwtRequests];
                }
                NSString *requestId = [[NSUUID UUID] UUIDString];
                if (completionCopy != nil) {
                    [strongSelf->_pendingUserJwtRequests setObject:completionCopy forKey:requestId];
                    __weak Gleapsdk *timeoutWeakSelf = strongSelf;
                    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(kGleapUserJwtTimeoutSeconds * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
                        Gleapsdk *timeoutSelf = timeoutWeakSelf;
                        if (timeoutSelf == nil || timeoutSelf->_pendingUserJwtRequests == nil) {
                            return;
                        }
                        [timeoutSelf->_pendingUserJwtRequests removeObjectForKey:requestId];
                    });
                }
                [strongSelf sendEventWithName:@"userJwtRequested" body:@{ @"requestId": requestId }];
            });
        }];
    });
}

RCT_EXPORT_METHOD(userJwtProviderResult:(NSString *)requestId token:(NSString *)token)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        if (![requestId isKindOfClass:[NSString class]] || self->_pendingUserJwtRequests == nil) {
            return;
        }
        void (^completion)(NSString * _Nullable) = [self->_pendingUserJwtRequests objectForKey: requestId];
        if (completion != nil) {
            [self->_pendingUserJwtRequests removeObjectForKey: requestId];
            completion([token isKindOfClass: [NSString class]] && [token length] > 0 ? token : nil);
        }
    });
}

RCT_EXPORT_METHOD(setCustomData:(NSString *)key andValue:(NSString *)value)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setCustomData: value forKey: key];
    });
}

RCT_EXPORT_METHOD(removeCustomDataForKey:(NSString *)key)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap removeCustomDataForKey: key];
    });
}

RCT_EXPORT_METHOD(clearCustomData)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap clearCustomData];
    });
}

RCT_EXPORT_METHOD(setRegion: (NSString *)region)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setRegion: region];
    });
}

RCT_EXPORT_METHOD(setApiUrl: (NSString *)apiUrl)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setApiUrl: apiUrl];
    });
}

RCT_EXPORT_METHOD(setWSApiUrl: (NSString *)wsApiUrl)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setWSApiUrl: wsApiUrl];
    });
}

RCT_EXPORT_METHOD(setRealtimeHost: (NSString *)realtimeHost)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setRealtimeHost: realtimeHost];
    });
}

RCT_EXPORT_METHOD(setFrameUrl: (NSString *)frameUrl)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setFrameUrl: frameUrl];
    });
}

RCT_EXPORT_METHOD(setBannerUrl: (NSString *)bannerUrl)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setBannerUrl: bannerUrl];
    });
}

RCT_EXPORT_METHOD(setModalUrl: (NSString *)modalUrl)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap setModalUrl: modalUrl];
    });
}

RCT_EXPORT_METHOD(showFeedbackButton: (BOOL)show)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap showFeedbackButton: show];
    });
}

RCT_EXPORT_METHOD(trackPage:(NSString *)pageName)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        if (![pageName isKindOfClass:[NSString class]]) {
            return;
        }
        [Gleap trackEvent: @"pageView" withData: @{
            @"page": pageName
        }];
    });
}

RCT_EXPORT_METHOD(trackEvent:(NSString *)name andData:(NSDictionary *)data)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        if (![name isKindOfClass:[NSString class]]) {
            return;
        }
        NSDictionary *safeData = [data isKindOfClass:[NSDictionary class]] ? data : nil;
        [Gleap trackEvent: name withData: safeData];
    });
}

RCT_EXPORT_METHOD(removeAllAttachments)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        [Gleap removeAllAttachments];
    });
}

RCT_EXPORT_METHOD(addAttachment:(NSString *)base64file withFileName:(NSString *)fileName)
{
    dispatch_async(dispatch_get_main_queue(), ^{
        if (![base64file isKindOfClass:[NSString class]] || base64file.length == 0 ||
            ![fileName isKindOfClass:[NSString class]] || fileName.length == 0) {
            NSLog(@"[Gleap]: Invalid attachment parameters passed.");
            return;
        }
        NSString *encoded = base64file;
        if ([encoded hasPrefix:@"data:"]) {
            NSRange markerRange = [encoded rangeOfString:@";base64," options:NSCaseInsensitiveSearch];
            if (markerRange.location != NSNotFound) {
                encoded = [encoded substringFromIndex:NSMaxRange(markerRange)];
            } else {
                NSRange commaRange = [encoded rangeOfString:@","];
                if (commaRange.location != NSNotFound) {
                    encoded = [encoded substringFromIndex:NSMaxRange(commaRange)];
                }
            }
        }
        NSData *fileData = [[NSData alloc] initWithBase64EncodedString:encoded options:NSDataBase64DecodingIgnoreUnknownCharacters];
        if (fileData != nil && fileData.length > 0) {
            [Gleap addAttachmentWithData: fileData andName: fileName];
        } else {
            NSLog(@"[Gleap]: Invalid base64 string passed.");
        }
    });
}

- (void)dealloc
{
    @try {
        [self removeNotificationObservers];
        [self failPendingAgentToolExecutionsWithMessage:@"Tool execution failed: React Native bridge destroyed."];
        [self clearPendingUserJwtRequests];
        [[NSNotificationCenter defaultCenter] removeObserver:self];
    } @catch (id anException) {}
}

@end

