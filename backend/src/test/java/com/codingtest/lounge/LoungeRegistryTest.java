package com.codingtest.lounge;

import com.codingtest.lounge.LoungeMessages.AvatarPosition;
import com.codingtest.lounge.LoungeMessages.JoinRequest;
import com.codingtest.lounge.LoungeMessages.MoveRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class LoungeRegistryTest {

	private final LoungeRegistry registry = new LoungeRegistry();

	@Test
	@DisplayName("한 주기에 여러 번 움직인 아바타는 마지막 위치 하나만 나가고, 가져간 뒤에는 비어 있다")
	void takeMovesKeepsOnlyLastPosition() {
		join("a-1");
		join("a-2");

		registry.move("a-1", new MoveRequest(110, 100, "right", true));
		registry.move("a-1", new MoveRequest(120, 100, "right", false));
		registry.move("a-2", new MoveRequest(50, 60, "up", true));

		assertThat(registry.takeMoves()).containsExactlyInAnyOrder(
				new AvatarPosition("a-1", 120, 100, "right", false),
				new AvatarPosition("a-2", 50, 60, "up", true));
		assertThat(registry.takeMoves()).isEmpty();
	}

	@Test
	@DisplayName("움직인 뒤 앉았거나 나간 아바타는 이동 묶음에서 빠진다")
	void takeMovesSkipsSeatedAndLeftAvatars() {
		join("a-1");
		join("a-2");
		registry.move("a-1", new MoveRequest(110, 100, "right", true));
		registry.move("a-2", new MoveRequest(50, 60, "up", true));

		registry.sit("a-1", 3);
		registry.leave("a-2");

		List<AvatarPosition> moves = registry.takeMoves();
		assertThat(moves).isEmpty();
	}

	private void join(String avatarId) {
		registry.join(new LoungeIdentity(avatarId, null, null), new JoinRequest(null, "ginger", 100, 100, "down", null, null));
	}

}
