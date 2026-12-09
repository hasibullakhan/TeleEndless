package com.awd.teledrive.ui.screens.auth

import org.drinkless.tdlib.TdApi

/** How Telegram delivered the login verification code (#18). */
enum class CodeDeliveryKind {
    TELEGRAM_APP,
    SMS,
    CALL,
    FRAGMENT,
    OTHER
}

/**
 * Pure mapper from TDLib [TdApi.AuthorizationState] to [LoginUiState] so every login branch
 * (including code delivery info, new-account registration #32, and unsupported states #18)
 * is unit-testable without Android or TDLib runtime.
 */
object LoginStateMapper {

    fun deliveryKind(type: TdApi.AuthenticationCodeType?): CodeDeliveryKind = when (type) {
        is TdApi.AuthenticationCodeTypeTelegramMessage -> CodeDeliveryKind.TELEGRAM_APP
        is TdApi.AuthenticationCodeTypeSms,
        is TdApi.AuthenticationCodeTypeSmsWord,
        is TdApi.AuthenticationCodeTypeSmsPhrase,
        is TdApi.AuthenticationCodeTypeFirebaseAndroid,
        is TdApi.AuthenticationCodeTypeFirebaseIos -> CodeDeliveryKind.SMS
        is TdApi.AuthenticationCodeTypeCall,
        is TdApi.AuthenticationCodeTypeFlashCall,
        is TdApi.AuthenticationCodeTypeMissedCall -> CodeDeliveryKind.CALL
        is TdApi.AuthenticationCodeTypeFragment -> CodeDeliveryKind.FRAGMENT
        else -> CodeDeliveryKind.OTHER
    }

    fun map(
        state: TdApi.AuthorizationState?,
        apiConfigured: Boolean,
        graceOver: Boolean
    ): LoginUiState = when (state) {
        is TdApi.AuthorizationStateWaitTdlibParameters ->
            if (apiConfigured && !graceOver) LoginUiState.Loading else LoginUiState.InitialSetup
        is TdApi.AuthorizationStateWaitPhoneNumber -> LoginUiState.InitialSetup
        is TdApi.AuthorizationStateWaitCode -> {
            val info = state.codeInfo
            LoginUiState.EnteringCode(
                phoneNumber = info?.phoneNumber.orEmpty(),
                deliveryKind = deliveryKind(info?.type),
                nextDeliveryKind = info?.nextType?.let { deliveryKind(it) },
                timeoutSeconds = (info?.timeout ?: 0).coerceAtLeast(0),
                canResend = info?.nextType != null
            )
        }
        is TdApi.AuthorizationStateWaitPassword -> LoginUiState.EnteringPassword
        is TdApi.AuthorizationStateWaitRegistration -> LoginUiState.Registering(
            termsText = state.termsOfService?.text?.text.orEmpty()
        )
        is TdApi.AuthorizationStateReady -> LoginUiState.Success
        is TdApi.AuthorizationStateLoggingOut,
        is TdApi.AuthorizationStateClosing,
        is TdApi.AuthorizationStateClosed -> LoginUiState.Loading
        null -> if (!apiConfigured) LoginUiState.InitialSetup else LoginUiState.Loading
        else -> LoginUiState.UnsupportedState(state.javaClass.simpleName)
    }
}
