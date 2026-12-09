package com.awd.teledrive.ui.screens.auth

import org.drinkless.tdlib.TdApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LoginStateMapperTest {

    @Test
    fun waitCode_mapsDeliveryKindTimeoutAndResendFlag() {
        val codeInfo = TdApi.AuthenticationCodeInfo(
            "+8801700000000",
            TdApi.AuthenticationCodeTypeTelegramMessage(5),
            TdApi.AuthenticationCodeTypeSms(5),
            60
        )
        val ui = LoginStateMapper.map(TdApi.AuthorizationStateWaitCode(codeInfo), apiConfigured = true, graceOver = true)
        assertTrue(ui is LoginUiState.EnteringCode)
        val entering = ui as LoginUiState.EnteringCode
        assertEquals("+8801700000000", entering.phoneNumber)
        assertEquals(CodeDeliveryKind.TELEGRAM_APP, entering.deliveryKind)
        assertEquals(CodeDeliveryKind.SMS, entering.nextDeliveryKind)
        assertEquals(60, entering.timeoutSeconds)
        assertTrue(entering.canResend)
    }

    @Test
    fun waitCodeWithoutNextType_disablesResend() {
        val codeInfo = TdApi.AuthenticationCodeInfo(
            "+8801700000000",
            TdApi.AuthenticationCodeTypeSms(5),
            null,
            0
        )
        val ui = LoginStateMapper.map(TdApi.AuthorizationStateWaitCode(codeInfo), apiConfigured = true, graceOver = true)
        val entering = ui as LoginUiState.EnteringCode
        assertEquals(CodeDeliveryKind.SMS, entering.deliveryKind)
        assertFalse(entering.canResend)
    }

    @Test
    fun waitRegistration_mapsToRegisteringInsteadOfSilentAutoRegister() {
        val tos = TdApi.TermsOfService(TdApi.FormattedText("Agree to Telegram Terms.", emptyArray()), 16, false)
        val ui = LoginStateMapper.map(TdApi.AuthorizationStateWaitRegistration(tos), apiConfigured = true, graceOver = true)
        assertEquals(LoginUiState.Registering("Agree to Telegram Terms."), ui)
    }

    @Test
    fun unsupportedAuthState_mapsToRecoverableUnsupportedState() {
        val ui = LoginStateMapper.map(
            TdApi.AuthorizationStateWaitEmailAddress(false, false),
            apiConfigured = true,
            graceOver = true
        )
        assertEquals(LoginUiState.UnsupportedState("AuthorizationStateWaitEmailAddress"), ui)
    }

    @Test
    fun waitParameters_respectsStartupGraceWindow() {
        assertEquals(
            LoginUiState.Loading,
            LoginStateMapper.map(TdApi.AuthorizationStateWaitTdlibParameters(), apiConfigured = true, graceOver = false)
        )
        assertEquals(
            LoginUiState.InitialSetup,
            LoginStateMapper.map(TdApi.AuthorizationStateWaitTdlibParameters(), apiConfigured = true, graceOver = true)
        )
    }
}
