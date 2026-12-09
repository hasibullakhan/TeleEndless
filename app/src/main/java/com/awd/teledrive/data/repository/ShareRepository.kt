package com.awd.teledrive.data.repository

import com.awd.teledrive.data.remote.TelegramClient
import org.drinkless.tdlib.TdApi
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ShareRepository @Inject constructor(
    private val telegramClient: TelegramClient
) {
    fun getFolderInviteLink(chatId: Long, callback: (String?) -> Unit) {
        telegramClient.send(TdApi.GetChat(chatId)) { result ->
            if (result is TdApi.Chat) {
                // In some versions, the link is in Chat.inviteLink, in others we might need to get full info
                // Let's try to get full info if it's a supergroup
                val type = result.type
                if (type is TdApi.ChatTypeSupergroup) {
                    telegramClient.send(TdApi.GetSupergroupFullInfo(type.supergroupId)) { fullInfoResult ->
                        if (fullInfoResult is TdApi.SupergroupFullInfo) {
                            val inviteLink = fullInfoResult.inviteLink
                            if (inviteLink != null) {
                                callback(inviteLink.inviteLink)
                            } else {
                                createInviteLink(chatId, callback)
                            }
                        } else {
                            createInviteLink(chatId, callback)
                        }
                    }
                } else {
                    createInviteLink(chatId, callback)
                }
            } else {
                callback(null)
            }
        }
    }

    private fun createInviteLink(chatId: Long, callback: (String?) -> Unit) {
        telegramClient.send(TdApi.CreateChatInviteLink(chatId, "TeleEndless Share", 0, 0, false)) { inviteResult ->
            if (inviteResult is TdApi.ChatInviteLink) {
                callback(inviteResult.inviteLink)
            } else {
                callback(null)
            }
        }
    }

    fun getChatMembers(chatId: Long, callback: (List<TdApi.User>) -> Unit) {
        telegramClient.send(TdApi.GetChatAdministrators(chatId)) { adminResult ->
            if (adminResult is TdApi.ChatMembers) {
                val userIds = adminResult.members.mapNotNull { (it.memberId as? TdApi.MessageSenderUser)?.userId }
                if (userIds.isEmpty()) {
                    callback(emptyList())
                    return@send
                }
                val users = java.util.Collections.synchronizedList(mutableListOf<TdApi.User>())
                val pending = java.util.concurrent.atomic.AtomicInteger(userIds.size)

                userIds.forEach { userId ->
                    telegramClient.send(TdApi.GetUser(userId)) { userResult ->
                        if (userResult is TdApi.User) {
                            users.add(userResult)
                        }
                        if (pending.decrementAndGet() == 0) {
                            callback(synchronized(users) { users.toList() })
                        }
                    }
                }
            } else {
                callback(emptyList())
            }
        }
    }

    fun shareFileToPhone(phoneNumber: String, messageId: Long, fromChatId: Long, callback: (Boolean, String?) -> Unit) {
        telegramClient.send(TdApi.SearchUserByPhoneNumber(phoneNumber, false)) { result ->
            if (result is TdApi.User) {
                telegramClient.send(TdApi.CreatePrivateChat(result.id, false)) { chatResult ->
                    if (chatResult is TdApi.Chat) {
                        val options = TdApi.MessageSendOptions().apply {
                            disableNotification = false
                            fromBackground = false
                        }
                        telegramClient.send(
                            TdApi.ForwardMessages(
                                chatResult.id,
                                null, // topicId
                                fromChatId,
                                longArrayOf(messageId),
                                options,
                                false,
                                false
                            )
                        ) { forwardResult ->
                            when (forwardResult) {
                                is TdApi.Messages -> callback(true, null)
                                is TdApi.Error -> callback(false, forwardResult.message)
                                else -> callback(false, "Failed to forward message")
                            }
                        }
                    } else if (chatResult is TdApi.Error) {
                        callback(false, chatResult.message)
                    } else {
                        callback(false, "Could not open chat with user")
                    }
                }
            } else if (result is TdApi.Error) {
                callback(false, result.message)
            } else {
                callback(false, "User not found")
            }
        }
    }
}
