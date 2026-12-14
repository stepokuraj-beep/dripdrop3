package pl.dripdrop;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.enums.BlockHalf;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.state.property.Properties;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

/**
 * DripDrop - petla zrzucania dripstone'a na JEDNEJ klapie, z menu (V).
 *
 * BEZ KUCANIA. Gracz tylko obraca glowe w strone klapy (zawsze lekko w gore,
 * zeby dripstone wisial czubkiem w dol).
 *
 * Kazdy krok czeka na potwierdzenie z serwera, wiec klapa nie "lata":
 *   PLACE      - kladzie dripstone pod klapa, klikajac w sasiedni, pelny blok
 *                (klik w sama klape ja otwieral, a bez kucania nie da sie jej ominac),
 *   CONFIRM    - czeka kilka tickow, az serwer potwierdzi, ze dripstone wisi;
 *                dopiero wtedy OTWIERA klape,
 *   WAIT_FALL  - czeka, az dripstone SPADNIE (serwer usunie blok); dopiero
 *                wtedy ZAMYKA klape,
 *   WAIT_CLOSED- czeka na potwierdzenie zamkniecia i odstep z suwaka, potem od nowa.
 * Dodatkowo klapa nigdy nie jest klikana czesciej niz co MIN_CLICK_GAP tickow.
 *
 * Wymagania: pointed dripstone na pasku, drewniana klapa w dolnej polowie bloku,
 * a obok miejsca pod klapa (sciana/podloga) pelny, zwykly blok.
 */
public class DripDropClient implements ClientModInitializer {

	/** Ile tickow klapa jest otwarta, zanim ja zamkniemy (dripstone musi zdazyc spasc). */
	private static final int CLOSE_AFTER_TICKS = 4;
	/** Jesli dripstone dalej wisi po tylu tickach, zamykamy klape mimo to. */
	private static final int CLOSE_TIMEOUT = 40;
	/** Tyle tickow czekamy na potwierdzenie serwera po kazdej akcji. */
	private static final int CONFIRM_TICKS = 3;
	/** Minimalny odstep miedzy dwoma klikniesciami w klape. */
	private static final int MIN_CLICK_GAP = 4;
	/** Najszybciej: co 3 ticki (ok. 6,7/s). Najwolniej: co 100 tickow (0,2/s). */
	private static final int MIN_CYCLE = 3;
	private static final int MAX_CYCLE = 100;
	private static final double MIN_RATE = 0.2;
	private static final double MAX_RATE = 6.7;
	/** Ile nieudanych prob polozenia, zanim pokazemy ostrzezenie. */
	private static final int WARN_AFTER_FAILS = 6;

	private enum Phase { PLACE, CONFIRM, WAIT_FALL, WAIT_CLOSED }

	private static KeyBinding toggleKey;
	private static boolean enabled = false;
	private static BlockPos target = null;
	/** Co ile tickow zaczynamy nowy drip (20 tickow = 1 s). Ustawiane suwakiem w menu. */
	private static int cycleTicks = 10;
	private static int ticks = 0;
	private static int lastMsg = -1000;

	private static Phase phase = Phase.PLACE;
	private static int phaseAt = 0;
	private static int lastClickAt = -1000;
	private static int cycleStartAt = -1000;
	private static int failCount = 0;

	@Override
	public void onInitializeClient() {
		toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
				"key.dripdrop.toggle",
				InputUtil.Type.KEYSYM,
				GLFW.GLFW_KEY_V,
				"category.dripdrop"
		));
		ClientTickEvents.END_CLIENT_TICK.register(DripDropClient::tick);
	}

	private static void tick(MinecraftClient client) {
		ticks++;

		while (toggleKey.wasPressed()) {
			if (client.player != null && client.world != null && client.currentScreen == null) {
				client.setScreen(new DripScreen(pickTarget(client)));
			}
		}

		if (!enabled || target == null) return;

		ClientPlayerEntity player = client.player;
		ClientWorld world = client.world;
		if (player == null || world == null || client.interactionManager == null) return;
		if (client.currentScreen != null || player.isSpectator()) return;

		BlockState trapdoor = world.getBlockState(target);
		if (!isWoodenBottomTrapdoor(trapdoor)) {
			disable(client, "DripDrop: OFF (klapa zniknela)");
			return;
		}

		double range = player.getBlockInteractionRange();
		if (player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(target)) > range * range) {
			message(player, "DripDrop: klapa poza zasiegiem");
			return;
		}

		// Glowa caly czas zwrocona na klape (serwer dostaje rotacje z pakietu ruchu
		// w tym ticku, wiec przy kladzeniu w nastepnym ticku jest juz aktualna).
		lookAt(player, Vec3d.ofCenter(target));

		boolean open = trapdoor.get(Properties.OPEN);
		BlockPos below = target.down();
		BlockState under = world.getBlockState(below);
		int inPhase = ticks - phaseAt;

		switch (phase) {
			case PLACE: {
				if (open) {
					// zostala otwarta po poprzednim cyklu - zamknij (z odstepem)
					if (canClick()) {
						click(client, player, target);
						setPhase(Phase.WAIT_CLOSED);
					}
					return;
				}
				if (isHangingDripstone(under)) {
					setPhase(Phase.CONFIRM); // juz wisi - tylko potwierdz i otworz
					return;
				}
				if (!under.isAir()) return; // pod klapa cos innego - czekamy
				if (ticks - cycleStartAt < cycleTicks) return; // tempo z suwaka

				int dripSlot = findDripstoneSlot(player);
				if (dripSlot < 0) {
					message(player, "DripDrop: brak pointed dripstone na pasku");
					return;
				}
				BlockHitResult anchor = findAnchor(world, below, player);
				if (anchor == null) {
					message(player, "DripDrop: obok miejsca pod klapa brak pelnego bloku (sciana/podloga)");
					return;
				}
				player.getInventory().selectedSlot = dripSlot;
				client.interactionManager.interactBlock(player, Hand.MAIN_HAND, anchor);
				player.swingHand(Hand.MAIN_HAND);
				cycleStartAt = ticks;
				setPhase(Phase.CONFIRM);
				return;
			}
			case CONFIRM: {
				if (open) {
					setPhase(Phase.WAIT_FALL);
					return;
				}
				if (inPhase < CONFIRM_TICKS) return; // czekamy na potwierdzenie serwera
				if (!isHangingDripstone(under)) {
					// serwer nie przyjal polozenia (albo spadajacy blok jeszcze zajmuje miejsce)
					failCount++;
					if (failCount == WARN_AFTER_FAILS) {
						message(player, "DripDrop: nie udaje sie polozyc dripstone'a pod klapa");
					}
					setPhase(Phase.PLACE);
					return;
				}
				if (!canClick()) return;
				failCount = 0;
				click(client, player, target); // OTWORZ - dripstone wisi potwierdzony
				setPhase(Phase.WAIT_FALL);
				return;
			}
			case WAIT_FALL: {
				if (!open) {
					// otwarcie nie przeszlo na serwerze - po odczekaniu probuj ponownie
					if (inPhase >= CONFIRM_TICKS) setPhase(Phase.CONFIRM);
					return;
				}
				boolean fell = !isHangingDripstone(under);
				if (inPhase < CLOSE_AFTER_TICKS) return;
				if (!fell && inPhase < CLOSE_TIMEOUT) return; // czekamy az dripstone spadnie
				if (!canClick()) return;
				click(client, player, target); // ZAMKNIJ - dripstone juz spadl
				setPhase(Phase.WAIT_CLOSED);
				return;
			}
			case WAIT_CLOSED: {
				if (open) {
					// zamkniecie nie przeszlo - po odczekaniu wroc do zamykania
					if (inPhase >= CONFIRM_TICKS) setPhase(Phase.WAIT_FALL);
					return;
				}
				if (inPhase >= CONFIRM_TICKS) setPhase(Phase.PLACE);
				return;
			}
		}
	}

	private static void setPhase(Phase next) {
		phase = next;
		phaseAt = ticks;
	}

	private static boolean canClick() {
		return ticks - lastClickAt >= MIN_CLICK_GAP;
	}

	private static void click(MinecraftClient client, ClientPlayerEntity player, BlockPos pos) {
		BlockHitResult hit = new BlockHitResult(Vec3d.ofCenter(pos), Direction.UP, pos, false);
		client.interactionManager.interactBlock(player, Hand.MAIN_HAND, hit);
		player.swingHand(Hand.MAIN_HAND);
		lastClickAt = ticks;
	}

	// ------------------------------------------------------------------ glowa i klikanie

	/** Obraca glowe w strone punktu, ale nigdy w dol (pitch <= -20): dripstone wisi wtedy czubkiem w dol. */
	private static void lookAt(ClientPlayerEntity player, Vec3d point) {
		Vec3d eye = player.getEyePos();
		double dx = point.x - eye.x;
		double dy = point.y - eye.y;
		double dz = point.z - eye.z;
		double horizontal = Math.sqrt(dx * dx + dz * dz);
		float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
		float pitch = (float) -Math.toDegrees(Math.atan2(dy, horizontal));
		pitch = Math.max(-90.0f, Math.min(pitch, -20.0f));
		player.setYaw(yaw);
		player.setPitch(pitch);
		player.setHeadYaw(yaw);
	}

	/**
	 * Szuka pelnego, zwyklego bloku obok miejsca "cell" (pod klapa), w ktory mozna
	 * kliknac bez kucania, zeby dripstone powstal wlasnie w "cell".
	 */
	private static BlockHitResult findAnchor(ClientWorld world, BlockPos cell, ClientPlayerEntity player) {
		double range = player.getBlockInteractionRange();
		double rangeSq = range * range;
		Vec3d eye = player.getEyePos();

		Direction[] dirs = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.DOWN};
		BlockHitResult best = null;
		double bestDist = Double.MAX_VALUE;

		for (Direction dir : dirs) {
			BlockPos neighbor = cell.offset(dir);
			if (!isSafeAnchor(world, neighbor)) continue;

			Direction face = dir.getOpposite(); // sciana sasiada zwrocona w strone "cell"
			Vec3d hitPos = Vec3d.ofCenter(neighbor).add(
					face.getOffsetX() * 0.5, face.getOffsetY() * 0.5, face.getOffsetZ() * 0.5);
			double d = eye.squaredDistanceTo(hitPos);
			if (d > rangeSq || d >= bestDist) continue;

			best = new BlockHitResult(hitPos, face, neighbor, false);
			bestDist = d;
		}
		return best;
	}

	private static boolean isSafeAnchor(ClientWorld world, BlockPos pos) {
		BlockState s = world.getBlockState(pos);
		return s.isSolidBlock(world, pos)
				&& s.isFullCube(world, pos)
				&& !s.hasBlockEntity()
				&& !s.isOf(Blocks.CRAFTING_TABLE)
				&& !s.isOf(Blocks.NOTE_BLOCK)
				&& !s.isOf(Blocks.CARTOGRAPHY_TABLE)
				&& !s.isOf(Blocks.SMITHING_TABLE)
				&& !s.isOf(Blocks.LOOM);
	}

	// ------------------------------------------------------------------ cel

	/** Klapa, na ktora patrzysz, a jesli na zadna - najblizsza w zasiegu (albo null). */
	private static BlockPos pickTarget(MinecraftClient client) {
		ClientPlayerEntity player = client.player;
		ClientWorld world = client.world;
		if (player == null || world == null) return null;

		if (client.crosshairTarget instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK) {
			if (isWoodenBottomTrapdoor(world.getBlockState(hit.getBlockPos()))) {
				return hit.getBlockPos();
			}
		}
		return findNearestTrapdoor(player, world);
	}

	private static void enableTarget(MinecraftClient client, BlockPos pos) {
		target = pos;
		enabled = true;
		phase = Phase.PLACE;
		phaseAt = ticks;
		lastClickAt = -1000;
		cycleStartAt = -1000;
		failCount = 0;
		if (client.player != null) {
			client.player.sendMessage(Text.literal("DripDrop: ON  klapa " + pos.getX() + " " + pos.getY() + " " + pos.getZ()), true);
		}
	}

	private static void disable(MinecraftClient client, String msg) {
		enabled = false;
		target = null;
		if (msg != null && client.player != null) {
			client.player.sendMessage(Text.literal(msg), true);
		}
	}

	private static BlockPos findNearestTrapdoor(ClientPlayerEntity player, ClientWorld world) {
		double range = player.getBlockInteractionRange();
		double rangeSq = range * range;
		Vec3d eye = player.getEyePos();
		BlockPos center = player.getBlockPos();
		int r = (int) Math.ceil(range) + 1;

		BlockPos best = null;
		double bestDist = Double.MAX_VALUE;
		BlockPos.Mutable pos = new BlockPos.Mutable();

		for (int dx = -r; dx <= r; dx++) {
			for (int dy = -r; dy <= r; dy++) {
				for (int dz = -r; dz <= r; dz++) {
					pos.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
					double d = eye.squaredDistanceTo(Vec3d.ofCenter(pos));
					if (d > rangeSq || d >= bestDist) continue;
					if (isWoodenBottomTrapdoor(world.getBlockState(pos))) {
						best = pos.toImmutable();
						bestDist = d;
					}
				}
			}
		}
		return best;
	}

	// ------------------------------------------------------------------ menu

	private static class DripScreen extends Screen {
		private final BlockPos pending;
		private ButtonWidget toggleButton;

		DripScreen(BlockPos pending) {
			super(Text.literal("DripDrop"));
			this.pending = pending;
		}

		@Override
		protected void init() {
			int cx = this.width / 2;
			int cy = this.height / 2;

			toggleButton = ButtonWidget.builder(toggleLabel(), b -> onToggle())
					.dimensions(cx - 100, cy - 30, 200, 20)
					.build();
			addDrawableChild(toggleButton);

			addDrawableChild(new SpeedSlider(cx - 100, cy, 200, 20));

			addDrawableChild(ButtonWidget.builder(Text.literal("Gotowe"), b -> this.close())
					.dimensions(cx - 100, cy + 30, 200, 20)
					.build());
		}

		private Text toggleLabel() {
			return Text.literal("Auto-drip: " + (enabled ? "WLACZONY" : "WYLACZONY"));
		}

		private void onToggle() {
			MinecraftClient client = MinecraftClient.getInstance();
			if (enabled) {
				disable(client, "DripDrop: OFF");
			} else if (pending != null) {
				enableTarget(client, pending);
			}
			toggleButton.setMessage(toggleLabel());
		}

		@Override
		public void render(DrawContext context, int mouseX, int mouseY, float delta) {
			super.render(context, mouseX, mouseY, delta);
			int cx = this.width / 2;
			int cy = this.height / 2;

			context.drawCenteredTextWithShadow(this.textRenderer, this.title, cx, cy - 70, 0xFFFFFF);

			BlockPos shown = (enabled && target != null) ? target : pending;
			Text info = shown != null
					? Text.literal("Klapa: " + shown.getX() + " " + shown.getY() + " " + shown.getZ())
					: Text.literal("Brak klapy - najedz na klape i nacisnij V");
			context.drawCenteredTextWithShadow(this.textRenderer, info, cx, cy - 50, 0xAAAAAA);
		}

		@Override
		public boolean shouldPause() {
			return false;
		}
	}

	/** Suwak: lewo = wolno (0,2/s), prawo = szybko (6,7/s). */
	private static class SpeedSlider extends SliderWidget {
		SpeedSlider(int x, int y, int width, int height) {
			super(x, y, width, height, Text.empty(), rateToSlider(20.0 / cycleTicks));
			updateMessage();
		}

		@Override
		protected void updateMessage() {
			setMessage(Text.literal("Predkosc: " + String.format("%.1f", sliderToRate(this.value)) + " dripa/s"));
		}

		@Override
		protected void applyValue() {
			double rate = sliderToRate(this.value);
			cycleTicks = Math.max(MIN_CYCLE, Math.min(MAX_CYCLE, (int) Math.round(20.0 / rate)));
		}
	}

	private static double sliderToRate(double value) {
		double rate = MIN_RATE + value * (MAX_RATE - MIN_RATE);
		return Math.round(rate * 10.0) / 10.0;
	}

	private static double rateToSlider(double rate) {
		double v = (rate - MIN_RATE) / (MAX_RATE - MIN_RATE);
		return Math.max(0.0, Math.min(1.0, v));
	}

	// ------------------------------------------------------------------ pomocnicze

	private static boolean isWoodenBottomTrapdoor(BlockState state) {
		return state.isIn(BlockTags.TRAPDOORS)
				&& !state.isOf(Blocks.IRON_TRAPDOOR) // zelaznej nie da sie otworzyc reka
				&& state.get(Properties.BLOCK_HALF) == BlockHalf.BOTTOM;
	}

	private static boolean isHangingDripstone(BlockState state) {
		return state.isOf(Blocks.POINTED_DRIPSTONE)
				&& state.get(Properties.VERTICAL_DIRECTION) == Direction.DOWN;
	}

	private static int findDripstoneSlot(ClientPlayerEntity player) {
		PlayerInventory inv = player.getInventory();
		if (inv.getStack(inv.selectedSlot).isOf(Items.POINTED_DRIPSTONE)) return inv.selectedSlot;
		for (int i = 0; i < 9; i++) {
			if (inv.getStack(i).isOf(Items.POINTED_DRIPSTONE)) return i;
		}
		return -1;
	}

	private static void message(ClientPlayerEntity player, String text) {
		if (ticks - lastMsg > 100) {
			lastMsg = ticks;
			player.sendMessage(Text.literal(text), true);
		}
	}
}

