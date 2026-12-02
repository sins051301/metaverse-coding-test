package com.codingtest.lounge;

import com.codingtest.lounge.LoungeMessages.AvatarPosition;
import com.codingtest.lounge.LoungeMessages.MovesEvent;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * 이동을 받을 때마다 방송하지 않고, 주기마다 그사이 움직인 아바타들의 마지막 위치를 한 메시지로 묶어 방송한다.
 *
 * <p>받을 때마다 방송하면 N 명이 걸을 때 서버가 보내는 메시지가 초당 10N x N 개다 (한 사람이 100ms 마다 보내고, 그걸 N 명에게).
 * 묶으면 연결 하나가 받는 메시지는 인원과 상관없이 초당 10개라 보내는 메시지가 초당 10N 개로 준다. 실리는 위치 수는 그대로다.
 * 주기는 클라이언트가 보내는 간격·받는 쪽 보간 시간(100ms)과 같게 둔다. 그 대신 위치가 최대 한 주기 늦게 도착한다.
 */
@Component
class LoungeMoveBroadcaster {

	static final Duration INTERVAL = Duration.ofMillis(100);

	private final LoungeRegistry registry;
	private final SimpMessagingTemplate messagingTemplate;
	private final TaskScheduler scheduler;

	LoungeMoveBroadcaster(LoungeRegistry registry, SimpMessagingTemplate messagingTemplate,
			@Qualifier("loungeMoveScheduler") TaskScheduler scheduler) {
		this.registry = registry;
		this.messagingTemplate = messagingTemplate;
		this.scheduler = scheduler;
	}

	@EventListener(ApplicationReadyEvent.class)
	void start() {
		scheduler.scheduleAtFixedRate(this::broadcastMoves, INTERVAL);
	}

	void broadcastMoves() {
		List<AvatarPosition> moves = registry.takeMoves();
		if (!moves.isEmpty()) {
			messagingTemplate.convertAndSend(LoungeController.TOPIC, new MovesEvent(moves));
		}
	}

}
