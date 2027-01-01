package me.aap.fermata.addons.ai

import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ic_ai
import kotlinx.serialization.modules.PolymorphicModuleBuilder
import kotlinx.serialization.modules.subclass
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addons.ai.ui.AgentVoice
import me.aap.fermata.addons.ai.ui.AiChatRoute
import me.aap.fermata.addons.ai.ui.AiChatsRoute
import me.aap.fermata.addons.ai.ui.AiSettingsRoute
import me.aap.fermata.addons.ai.ui.AiSettingsScreen
import me.aap.fermata.addons.ai.ui.ChatScreen
import me.aap.fermata.addons.ai.ui.ChatsScreen
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.Route

object AiAddon : Addon {
	override val id = "ai"
	override val name = "AI Agent"
	override val icon = IconRef.Res(Res.drawable.ic_ai)

	override fun PolymorphicModuleBuilder<Route>.routes() {
		subclass(AiChatRoute::class, AiChatRoute.serializer())
		subclass(AiChatsRoute::class, AiChatsRoute.serializer())
		subclass(AiSettingsRoute::class, AiSettingsRoute.serializer())
	}

	override fun start(ctx: AddonContext) {
		val agent = Agent(ctx)
		ctx.launcher(id, name, icon, AiChatRoute)
		ctx.settingsPage(AiSettingsRoute)
		val voice = AgentVoice(agent)
		ctx.voiceAssistant(voice)
		ctx.overlay { voice.Overlay() }
		ctx.screens { nav ->
			entry<AiChatRoute> { ChatScreen(agent, voice, { nav.push(AiChatsRoute) }, nav::back) }
			entry<AiChatsRoute> { ChatsScreen(agent, nav::back) }
			entry<AiSettingsRoute> { AiSettingsScreen(agent, nav::back) }
		}
	}
}
