package com.ghastbot.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;

/**
 * Ghast Bot (client-side only, Minecraft 1.21.11).
 *
 * Press G to toggle. While on, it loops through:
 *   IDLE      -> look for a ghast within SEARCH_RANGE
 *   ATTACK    -> fly to it and hit it with a sword from your hotbar
 *   COLLECT   -> fly over the dropped ghast tears / gunpowder to pick them up
 *   OPEN_CHEST-> send "/ec"
 *   DEPOSIT   -> shift-click ghast tears and gunpowder into the chest, close it
 *
 * Requirements: you must be allowed to fly (creative mode or a server /fly),
 * and you need a sword in your hotbar.
 */
public class GhastBotClient implements ClientModInitializer {

	// ---- Settings: change these and rebuild ----
	private static final String COMMAND = "ec";          // sent without the leading slash
	private static final double SEARCH_RANGE = 64.0;     // how far away to look for ghasts
	private static final double FLY_SPEED = 0.5;         // blocks per tick (vanilla creative flight is ~0.5)
	private static final double STOP_DISTANCE = 2.0;     // hover this close to the ghast's body
	private static final double REACH = 3.0;             // only swing when this close to the ghast's body
	private static final double DROP_RADIUS = 16.0;      // where to look for drops around the kill spot
	private static final float MIN_HEALTH = 12.0f;       // bot turns itself off at or below this, hearts + absorption (12 = 6 hearts)
	private static final String PANIC_COMMAND = "";      // optional, e.g. "spawn" or "home": sent once when health gets low
	private static final double FIREBALL_RANGE = 8.0;    // looks for ghast fireballs this close and punches them back
	private static final double DROP_HOVER = 1.4;        // hover this far above drops so your feet never touch the floor (magma!)
	private static final int ATTACK_TIMEOUT = 20 * 60;   // give up on a ghast after 60 seconds
	private static final int COLLECT_TIMEOUT = 20 * 6;   // max time spent picking up drops
	private static final int DROP_WAIT = 10;             // ticks to wait for drops to show up
	private static final int MENU_TIMEOUT = 20 * 3;      // max wait for the chest to open after the command
	private static final int CLICK_DELAY = 2;            // ticks between item moves
	private static final int IDLE_COOLDOWN = 20;         // ticks to rest between kills

	private enum State { IDLE, ATTACK, COLLECT, OPEN_CHEST, DEPOSIT }

	private KeyMapping toggleKey;
	private boolean enabled = false;

	private State state = State.IDLE;
	private int stateTicks = 0;
	private int cooldown = 0;
	private int clickDelay = 0;
	private boolean finishing = false;
	private int fireballCooldown = 0;

	private Entity target = null;
	private Vec3 lastKillPos = Vec3.ZERO;
	private final Deque<Integer> queue = new ArrayDeque<>();

	@Override
	public void onInitializeClient() {
		KeyMapping.Category category = KeyMapping.Category.register(
				Identifier.fromNamespaceAndPath("ghastbot", "main"));
		toggleKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
				"key.ghastbot.toggle",
				InputConstants.Type.KEYSYM,
				GLFW.GLFW_KEY_G,
				category
		));
		ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
	}

	// ------------------------------------------------------------------
	// Main tick
	// ------------------------------------------------------------------

	private void onTick(Minecraft mc) {
		while (toggleKey.consumeClick()) {
			enabled = !enabled;
			resetState();
			say(mc, enabled ? "ON" : "OFF");
		}
		if (!enabled) return;

		LocalPlayer player = mc.player;
		if (player == null || mc.level == null || mc.gameMode == null) {
			// Left the world: switch off so it doesn't surprise you next time.
			enabled = false;
			resetState();
			return;
		}

		// ---- Safety checks (run every tick) ----
		float hp = player.getHealth() + player.getAbsorptionAmount();
		if (hp <= MIN_HEALTH) {
			if (!PANIC_COMMAND.isEmpty()) player.connection.sendCommand(PANIC_COMMAND);
			if (mc.screen != null) player.closeContainer();
			stop(mc, "health is low (" + Math.round(hp / 2.0f * 10) / 10.0 + " hearts). Heal up before turning it on again.");
			return;
		}
		if (player.isInLava()) {
			player.setDeltaMovement(0, 0.6, 0);
			stop(mc, "you are in lava!");
			return;
		}
		if (!player.getAbilities().mayfly) {
			stop(mc, "you can no longer fly.");
			return;
		}

		boolean chestPhase = state == State.OPEN_CHEST || state == State.DEPOSIT;
		if (mc.screen != null && !chestPhase) return; // pause while another screen is open

		stateTicks++;
		if (fireballCooldown > 0) fireballCooldown--;
		if (state != State.IDLE && !player.onGround() && !player.getAbilities().flying) {
			player.getAbilities().flying = true;
			player.onUpdateAbilities();
		}
		switch (state) {
			case IDLE -> tickIdle(mc, player);
			case ATTACK -> tickAttack(mc, player);
			case COLLECT -> tickCollect(mc, player);
			case OPEN_CHEST -> tickOpenChest(mc, player);
			case DEPOSIT -> tickDeposit(mc, player);
		}
	}

	// ------------------------------------------------------------------
	// States
	// ------------------------------------------------------------------

	private void tickIdle(Minecraft mc, LocalPlayer player) {
		if (cooldown > 0) {
			cooldown--;
			return;
		}
		Entity ghast = findNearestGhast(mc, player);
		if (ghast == null) return;

		if (!player.getAbilities().mayfly) {
			stop(mc, "you can't fly right now (needs creative mode or fly permission).");
			return;
		}
		if (!hasSword(player)) {
			stop(mc, "no sword in your hotbar.");
			return;
		}

		target = ghast;
		setState(State.ATTACK);
		say(mc, "Ghast found, attacking.");
	}

	private void tickAttack(Minecraft mc, LocalPlayer player) {
		if (target == null) {
			goIdle();
			return;
		}
		if (target.isRemoved() || !target.isAlive()) {
			lastKillPos = target.position();
			target = null;
			setState(State.COLLECT);
			return;
		}
		if (stateTicks > ATTACK_TIMEOUT) {
			say(mc, "Couldn't kill the ghast in time, giving up on it.");
			goIdle();
			return;
		}
		if (!selectSword(player)) {
			stop(mc, "no sword in your hotbar.");
			return;
		}
		if (deflectFireballs(mc, player)) return;

		Vec3 eye = player.getEyePosition();
		AABB body = target.getBoundingBox();
		Vec3 center = body.getCenter();
		double gap = Math.sqrt(body.distanceToSqr(eye));

		lookAt(player, center);

		if (gap > STOP_DISTANCE) {
			flyToward(player, center.subtract(eye), Math.min(FLY_SPEED, gap));
		} else {
			player.setDeltaMovement(Vec3.ZERO);
		}

		if (gap <= REACH && player.getAttackStrengthScale(0.5f) >= 1.0f) {
			mc.gameMode.attack(player, target);
			player.swing(InteractionHand.MAIN_HAND);
		}
	}

	private void tickCollect(Minecraft mc, LocalPlayer player) {
		if (stateTicks > COLLECT_TIMEOUT) {
			setState(State.OPEN_CHEST);
			return;
		}
		if (deflectFireballs(mc, player)) return;
		Vec3 drop = findNearestDrop(mc, player);
		if (drop == null) {
			player.setDeltaMovement(Vec3.ZERO);
			if (stateTicks >= DROP_WAIT) setState(State.OPEN_CHEST);
			return;
		}
		Vec3 playerCenter = player.position().add(0, player.getBbHeight() / 2.0, 0);
		// Hover above the item instead of flying into it, so we never touch the floor.
		Vec3 goal = drop.add(0, DROP_HOVER, 0);
		Vec3 delta = goal.subtract(playerCenter);
		if (delta.length() > 0.15) {
			flyToward(player, delta, Math.min(FLY_SPEED, delta.length()));
		} else {
			player.setDeltaMovement(Vec3.ZERO);
		}
	}

	private void tickOpenChest(Minecraft mc, LocalPlayer player) {
		player.setDeltaMovement(Vec3.ZERO);

		if (stateTicks == 1) {
			if (!hasDepositItems(player)) {
				// Nothing dropped (or already stored), so skip the chest.
				goIdle();
				return;
			}
			player.connection.sendCommand(COMMAND);
			return;
		}

		if (mc.screen instanceof AbstractContainerScreen<?> screen && screen.getMenu().containerId != 0) {
			AbstractContainerMenu menu = screen.getMenu();
			queue.clear();
			for (var slot : menu.slots) {
				if (slot.container == player.getInventory() && isDepositItem(slot.getItem())) {
					queue.add(slot.index);
				}
			}
			clickDelay = CLICK_DELAY;
			finishing = false;
			setState(State.DEPOSIT);
			return;
		}

		if (stateTicks > MENU_TIMEOUT) {
			stop(mc, "the chest didn't open after /" + COMMAND + " (does that command exist here?).");
		}
	}

	private void tickDeposit(Minecraft mc, LocalPlayer player) {
		if (!(mc.screen instanceof AbstractContainerScreen<?> screen) || screen.getMenu().containerId == 0) {
			goIdle(); // chest got closed on us
			return;
		}
		if (clickDelay > 0) {
			clickDelay--;
			return;
		}

		AbstractContainerMenu menu = screen.getMenu();
		Integer slotId = queue.pollFirst();
		if (slotId != null) {
			if (isDepositItem(menu.getSlot(slotId).getItem())) {
				mc.gameMode.handleInventoryMouseClick(menu.containerId, slotId, 0, ClickType.QUICK_MOVE, player);
			}
			clickDelay = CLICK_DELAY;
			return;
		}

		if (!finishing) {
			// Give the server a moment to confirm the last move before checking.
			finishing = true;
			clickDelay = 5;
			return;
		}

		boolean leftovers = hasDepositItems(player);
		player.closeContainer();
		if (leftovers) {
			stop(mc, "the chest looks full, some items are still in your inventory.");
		} else {
			goIdle();
		}
	}

	// ------------------------------------------------------------------
	// Helpers
	// ------------------------------------------------------------------

	private void setState(State next) {
		state = next;
		stateTicks = 0;
	}

	private void goIdle() {
		target = null;
		cooldown = IDLE_COOLDOWN;
		setState(State.IDLE);
	}

	private void resetState() {
		target = null;
		queue.clear();
		cooldown = 0;
		clickDelay = 0;
		finishing = false;
		setState(State.IDLE);
	}

	private void stop(Minecraft mc, String reason) {
		enabled = false;
		resetState();
		say(mc, "Stopped: " + reason);
	}

	private void say(Minecraft mc, String message) {
		if (mc.player != null) {
			mc.player.displayClientMessage(Component.literal("[Ghast Bot] " + message), false);
		}
	}

	private static boolean isDepositItem(ItemStack stack) {
		return stack.is(Items.GHAST_TEAR) || stack.is(Items.GUNPOWDER);
	}

	private static boolean hasDepositItems(LocalPlayer player) {
		Inventory inv = player.getInventory();
		for (int i = 0; i < inv.getContainerSize(); i++) {
			if (isDepositItem(inv.getItem(i))) return true;
		}
		return false;
	}

	private static boolean hasSword(LocalPlayer player) {
		Inventory inv = player.getInventory();
		for (int i = 0; i < 9; i++) {
			if (inv.getItem(i).is(ItemTags.SWORDS)) return true;
		}
		return false;
	}

	private static boolean selectSword(LocalPlayer player) {
		Inventory inv = player.getInventory();
		if (inv.getItem(inv.getSelectedSlot()).is(ItemTags.SWORDS)) return true;
		for (int i = 0; i < 9; i++) {
			if (inv.getItem(i).is(ItemTags.SWORDS)) {
				inv.setSelectedSlot(i);
				return true;
			}
		}
		return false;
	}

	private static Entity findNearestGhast(Minecraft mc, LocalPlayer player) {
		AABB area = player.getBoundingBox().inflate(SEARCH_RANGE);
		return mc.level.getEntities(EntityType.GHAST, area, Entity::isAlive)
				.stream()
				.min(Comparator.comparingDouble(g -> g.distanceToSqr(player)))
				.orElse(null);
	}

	/** Position of the closest dropped ghast tear / gunpowder near the kill spot, or null. */
	private Vec3 findNearestDrop(Minecraft mc, LocalPlayer player) {
		AABB area = new AABB(lastKillPos, lastKillPos).inflate(DROP_RADIUS);
		return mc.level.getEntities(EntityType.ITEM, area, e -> e.isAlive() && isDepositItem(e.getItem()))
				.stream()
				.min(Comparator.comparingDouble(e -> e.distanceToSqr(player)))
				.map(Entity::position)
				.orElse(null);
	}

	/** Punches an incoming ghast fireball back at the ghast. Returns true if a fireball is in reach. */
	private boolean deflectFireballs(Minecraft mc, LocalPlayer player) {
		AABB area = player.getBoundingBox().inflate(FIREBALL_RANGE);
		Entity fireball = mc.level.getEntities(EntityType.FIREBALL, area, Entity::isAlive)
				.stream()
				.min(Comparator.comparingDouble(f -> f.distanceToSqr(player)))
				.orElse(null);
		if (fireball == null) return false;

		AABB box = fireball.getBoundingBox();
		if (Math.sqrt(box.distanceToSqr(player.getEyePosition())) > REACH) return false;

		player.setDeltaMovement(Vec3.ZERO);
		lookAt(player, box.getCenter());
		if (fireballCooldown <= 0) {
			mc.gameMode.attack(player, fireball);
			player.swing(InteractionHand.MAIN_HAND);
			fireballCooldown = 3;
		}
		return true;
	}

	/** Moves the player toward a direction, using flight (hops off the ground first if needed). */
	private static void flyToward(LocalPlayer player, Vec3 direction, double speed) {
		Vec3 velocity = direction.normalize().scale(speed);
		var abilities = player.getAbilities();
		if (player.onGround()) {
			velocity = new Vec3(velocity.x, Math.max(velocity.y, 0.3), velocity.z);
		} else if (!abilities.flying) {
			abilities.flying = true;
			player.onUpdateAbilities(); // tell the server we're flying
		}
		player.setDeltaMovement(velocity);
	}

	private static void lookAt(LocalPlayer player, Vec3 point) {
		Vec3 d = point.subtract(player.getEyePosition());
		double horizontal = Math.sqrt(d.x * d.x + d.z * d.z);
		player.setYRot((float) Math.toDegrees(Math.atan2(-d.x, d.z)));
		player.setXRot((float) -Math.toDegrees(Math.atan2(d.y, horizontal)));
	}
}
