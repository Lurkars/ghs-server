package de.champonthis.ghs.server.socket;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

import de.champonthis.ghs.server.businesslogic.Manager;

@Configuration
@EnableWebSocket
public class Config implements WebSocketConfigurer {

	private final MessageHandler messageHandler;
	private final Manager manager;

	public Config(MessageHandler messageHandler, Manager manager) {
		this.messageHandler = messageHandler;
		this.manager = manager;
	}

	@Override
	public void registerWebSocketHandlers(WebSocketHandlerRegistry webSocketHandlerRegistry) {
		webSocketHandlerRegistry.addHandler(messageHandler, "/").setAllowedOrigins("*");
	}

	@Bean
	public ServletServerContainerFactoryBean createServletServerContainerFactoryBean() {
		// allocated for every session, larger messages close the session
		ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
		container.setMaxTextMessageBufferSize(manager.getMaxMessageSize());
		container.setMaxBinaryMessageBufferSize(8 * 1024);
		return container;
	}

}
