package kr.hyperfishlog;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientEntityEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.ChatFormatting;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 낚시로 잡은 물고기의 이름과 별 등급(별 없음/빈별/은별/금별/보라별)을 내 채팅창에만 표시하는 클라이언트 모드.
 * Minecraft 26.3 (Mojang 이름 사용)
 *
 * - 별은 물고기 이름 바로 뒤의 특수 아이콘 글자(글꼴 hyperfarm:item/rank)이고, 글자 코드로 등급을 판정한다.
 * - 낚시 가방에 바로 들어가는 물고기는 낚는 순간 나타나는 떨어진 아이템(ItemEntity)으로 알아낸다.
 * - 가방 아이템 설명의 "물고기이름 | N개"는 종류별 총합이라서, 등급별 개수는 모드가 직접 센다.
 *   가방 창을 열면 안의 물고기를 읽어 정확하게 맞추고(설명의 총합과 일치할 때만),
 *   이후 낚을 때마다 해당 등급을 1씩 올린다. 팔거나 요리해서 개수가 바뀌면 가방을 다시 열어야 맞는다.
 */
public class HyperFishLogClient implements ClientModInitializer {

    /** 찌가 사라진 뒤 인벤토리 변화를 기다리는 시간(틱). 20틱 = 1초 */
    private static final int WATCH_TICKS = 40;

    /** 물고기 아이템 후보와 가방 개수 증가가 서로 짝을 찾을 수 있는 시간(틱) */
    private static final int CANDIDATE_TICKS = 20;

    /** true면 별 글자의 코드/색을 채팅에 같이 보여준다 (등급 판정이 맞는지 확인용) */
    private static final boolean DEBUG = false;

    // 별 아이콘은 글꼴 hyperfarm:item/rank 의 글자. U+E011(공백 글자)은 모든 별 물고기에 붙으므로 무시한다.
    private static final int CODE_EMPTY = 0xE003;   // 빈별: 캡처로 확인됨 (☆ 모양으로 그려짐)
    private static final int CODE_SILVER = 0xE000;  // 은별: 사용자 확인
    private static final int CODE_GOLD = 0xE001;    // 금별: 순서로 추정 (미확인)
    private static final int CODE_PURPLE2 = 0xE002; // 보라별: 순서로 추정 (미확인)
    private static final int CODE_PURPLE = 0x2605;  // 보라별: 일반 ★ 글자 (사용자 확인)

    /** 가방 설명 줄에서 "물고기이름 | 17개"를 읽는 패턴 */
    private static final Pattern LORE_COUNT = Pattern.compile("([^|\\n]+?)\\s*\\|\\s*(\\d+)\\s*개");

    private enum Tier {
        UNKNOWN("별 ?", "", ChatFormatting.RED),
        NONE("별 없음", "", ChatFormatting.DARK_GRAY),
        EMPTY("빈별", "☆", ChatFormatting.WHITE),
        SILVER("은별", "★", ChatFormatting.GRAY),
        GOLD("금별", "★", ChatFormatting.GOLD),
        PURPLE("보라별", "★", ChatFormatting.LIGHT_PURPLE);

        final String label;
        final String symbol;
        final ChatFormatting color;

        Tier(String label, String symbol, ChatFormatting color) {
            this.label = label;
            this.symbol = symbol;
            this.color = color;
        }
    }

    /** 이름 안에서 찾은 별 글자 하나 (코드값, 색 rgb, 없으면 -1) */
    private record Glyph(int codePoint, int rgb) {}

    /** 내 찌 근처에서 나타난 물고기 아이템 후보. 내 것인지는 내 가방/인벤토리 개수가 늘어야 확정된다. */
    private record Candidate(ItemStack stack, String name, Tier tier, int expire, Vec3 pos) {}

    /** 내 가방 개수는 늘었는데 아직 어떤 물고기 아이템인지 못 찾은 경우 */
    private record Awaiting(String name, int delta, int total, int expire) {}

    /** 낚시 중 나타난 떨어진 아이템(ItemEntity). 아이템 내용은 몇 틱 뒤에 도착하므로 기다렸다가 확인한다. */
    private static class Pending {
        final ItemEntity entity;
        int age = 0;

        Pending(ItemEntity entity) {
            this.entity = entity;
        }
    }

    /**
     * 내 찌/내 주변 이 거리(칸) 안에서 나타난 물고기 아이템만 "후보"로 둔다.
     * 내 것인지는 내 가방 개수가 늘었는지로 확정하고, 후보가 여러 개면 가장 가까운 것을 고른다.
     */
    private static final double NEAR_HOOK = 12.0;
    private static final double NEAR_PLAYER = 12.0;

    private Vec3 lastHookPos = null;
    private boolean hookOut = false;
    private int hookGoneTick = -10000;

    /** 직전 틱의 인벤토리: 아이템 종류(key) -> 총 개수 */
    private Map<String, Integer> prevTotals = null;
    private int watchLeft = 0;

    private final List<Pending> pending = new ArrayList<>();
    private int tickCounter = 0;

    private boolean bagWarned = false;

    private final List<Candidate> candidates = new ArrayList<>();
    private final List<Awaiting> awaiting = new ArrayList<>();

    /** 직전 틱의 가방 설명 합계: 물고기 이름 -> 총 개수 */
    private Map<String, Integer> prevBagTotals = null;
    /** 물고기 이름 -> 등급별 개수 (Tier 순서) */
    private final Map<String, int[]> tally = new HashMap<>();
    /** 등급별 개수를 믿어도 되는 물고기 이름 */
    private final Set<String> trusted = new HashSet<>();

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);

        // 서버가 채팅으로 알려 주는 "버프이름 32분 59초 남음"을 읽어서 화면에 남은 시간을 표시한다
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> readBuffMessage(message));
        HudElementRegistry.attachElementBefore(
                VanillaHudElements.CHAT,
                Identifier.fromNamespaceAndPath("hyperfish-log", "buff_timers"),
                this::renderBuffs);

        // 손에 든 도구의 남은 내구도를 화면에 표시한다
        HudElementRegistry.attachElementBefore(
                VanillaHudElements.CHAT,
                Identifier.fromNamespaceAndPath("hyperfish-log", "durability"),
                this::renderDurability);

        // 낚시 중(또는 직후)에 떨어진 아이템이 나타나면 기록해 둔다 (낚시 가방에 바로 들어가는 경우 대비)
        ClientEntityEvents.ENTITY_LOAD.register((entity, world) -> {
            if (entity instanceof ItemEntity itemEntity && watchLeft > 0 && isNearMyFishing(itemEntity)) {
                pending.add(new Pending(itemEntity));
            }
        });
    }

    private void onTick(Minecraft client) {
        Player player = client.player;
        if (player == null) {
            reset();
            return;
        }

        if (player.fishing != null) {
            watchLeft = WATCH_TICKS;
            lastHookPos = player.fishing.position(); // 내 찌의 마지막 위치 기억
            hookOut = true;
        } else if (watchLeft > 0) {
            watchLeft--;
        }
        if (player.fishing == null && hookOut) {
            hookOut = false;
            hookGoneTick = tickCounter; // 내가 낚싯줄을 감은 순간
        }
        boolean inWindow = watchLeft > 0;
        tickCounter++;
        if (player.isUsingItem()) lastUseTick = tickCounter;

        // 떨어진 아이템의 내용이 도착하면 물고기인지 확인해서 알린다
        for (Iterator<Pending> it = pending.iterator(); it.hasNext(); ) {
            Pending p = it.next();
            p.age++;
            ItemStack st = p.entity.getItem();
            if (!st.isEmpty()) {
                if (isFish(st)) {
                    addCandidate(client, st.copy(), p.entity.position());
                }
                it.remove();
            } else if (p.age > 20 || p.entity.isRemoved()) {
                it.remove();
            }
        }

        // 인벤토리의 아이템 종류별 총 개수를 직전 틱과 비교
        Map<String, Integer> totals = new HashMap<>();
        Map<String, ItemStack> stacks = new HashMap<>();
        int size = player.getInventory().getContainerSize();
        for (int i = 0; i < size; i++) {
            ItemStack s = player.getInventory().getItem(i);
            if (s.isEmpty()) continue;
            String key = keyOf(s);
            totals.merge(key, s.getCount(), Integer::sum);
            stacks.putIfAbsent(key, s);
        }

        if (prevTotals != null && inWindow) {
            for (Map.Entry<String, Integer> e : totals.entrySet()) {
                int before = prevTotals.getOrDefault(e.getKey(), 0);
                if (e.getValue() > before) {
                    ItemStack st = stacks.get(e.getKey());
                    if (st != null && isFish(st)) {
                        announceOwned(client, st.copy()); // 내 인벤토리가 실제로 늘었으니 내 물고기
                    }
                }
            }
        }
        prevTotals = totals;

        // 가방 설명의 합계 변화 처리 + 가방 창이 열려 있으면 등급별 개수 맞추기
        Map<String, Integer> bagTotals = parseBagTotals(player);
        if (!bagWarned && bagTotals.isEmpty()) {
            String problem = bagProblem(player);
            if (problem != null) {
                bagWarned = true;
                client.player.sendSystemMessage(Component.literal(problem).withStyle(ChatFormatting.RED));
            }
        }
        handleBag(client, bagTotals);
        syncFromScreen(client, player, bagTotals);

        // 짝을 못 찾은 후보는 버린다 (내 가방/인벤토리가 안 늘었으면 다른 사람의 물고기라는 뜻)
        // 단, 가방 설명은 물고기 3종까지만 보여 주므로(나머지는 "외 N종") 가방 합계로 못 찾는 물고기가 있다.
        // 내 찌 바로 옆(2.5칸 이내)에서 나온 것은 내 물고기로 보고 그대로 알려 준다.
        for (Iterator<Candidate> ci = candidates.iterator(); ci.hasNext(); ) {
            Candidate c = ci.next();
            if (tickCounter > c.expire()) {
                ci.remove();
                int created = c.expire() - CANDIDATE_TICKS;
                // 내가 줄을 감은 바로 그 순간에 내 찌 자리에서 나온 것만 (옆 사람 것은 내 찌가 물속에 있을 때 나온다)
                boolean mine = created >= hookGoneTick - 3 && created <= hookGoneTick + 12;
                if (mine && lastHookPos != null && c.pos().distanceToSqr(lastHookPos) < 2.5 * 2.5) {
                    announce(client, c.stack(), null);
                }
            }
        }

        // 내 가방은 늘었는데 짝이 되는 물고기 아이템을 끝내 못 찾았으면, 등급은 모르지만 이름과 개수는 알려 준다
        for (Iterator<Awaiting> it = awaiting.iterator(); it.hasNext(); ) {
            Awaiting a = it.next();
            if (tickCounter > a.expire()) {
                it.remove();
                announceBagOnly(client, a);
            }
        }
    }

    /**
     * 다른 사람이 낚은 물고기를 걸러내기 위해, 떨어진 아이템이 "내 찌 근처" 또는 "내 바로 옆"에서
     * 나타난 경우에만 내가 낚은 것으로 본다.
     */
    private boolean isNearMyFishing(ItemEntity item) {
        Minecraft mc = Minecraft.getInstance();
        Player player = mc.player;
        if (player == null) return false;

        Vec3 pos = item.position();
        if (lastHookPos != null && pos.distanceToSqr(lastHookPos) < NEAR_HOOK * NEAR_HOOK) return true;
        return pos.distanceToSqr(player.position()) < NEAR_PLAYER * NEAR_PLAYER;
    }

    private void reset() {
        lastHookPos = null;
        hookOut = false;
        prevTotals = null;
        prevBagTotals = null;
        candidates.clear();
        awaiting.clear();
        tally.clear();
        trusted.clear();
        pending.clear();
        watchLeft = 0;
    }

    // ---------------------------------------------------------------- 음식 버프 남은 시간

    /** "낚시 등급 보너스 + 2% 32분 59초 남음" 같은 채팅 줄을 읽는 패턴 (시간/분/초는 있는 것만) */
    private static final Pattern BUFF_LINE = Pattern.compile(
            "(.*?)\\s*(?:(\\d+)\\s*시간\\s*)?(?:(\\d+)\\s*분\\s*)?(?:(\\d+)\\s*초)?\\s*남음");

    private static final int MAX_BUFFS = 10;

    /** 버프 이름 -> 끝나는 시각(밀리초) */
    private final Map<String, Long> buffs = new LinkedHashMap<>();

    /** 내가 마지막으로 아이템을 쓰던(먹던) 틱, 버프 목록을 마지막으로 본 틱 */
    private int lastUseTick = -10000;
    private int buffListTick = -10000;
    private static final int OWN_BUFF_TICKS = 100;

    private void readBuffMessage(Component message) {
        long now = System.currentTimeMillis();
        for (String line : message.getString().split("\n")) {
            // 서버가 현재 버프 목록을 다시 알려 주는 줄이면 목록을 새로 시작 (끝난 버프가 남지 않게)
            if (line.contains("지금 걸린 버프")) {
                buffs.clear();
                buffListTick = tickCounter;
                continue;
            }

            // 내가 방금 먹었거나 내가 버프 목록을 열었을 때만 읽는다 (다른 사람이 먹은 알림은 무시)
            if (tickCounter - lastUseTick > OWN_BUFF_TICKS && tickCounter - buffListTick > OWN_BUFF_TICKS) continue;

            Matcher m = BUFF_LINE.matcher(line);
            if (!m.find()) continue;
            if (m.group(2) == null && m.group(3) == null && m.group(4) == null) continue;

            long seconds = 0;
            if (m.group(2) != null) seconds += Long.parseLong(m.group(2)) * 3600;
            if (m.group(3) != null) seconds += Long.parseLong(m.group(3)) * 60;
            if (m.group(4) != null) seconds += Long.parseLong(m.group(4));

            String name = stripStarGlyphs(m.group(1)).replaceFirst("^[\\-•·\\s]+", "").trim();
            if (name.isEmpty()) continue;

            buffs.remove(name); // 다시 먹으면 맨 아래로
            buffs.put(name, now + seconds * 1000L);
            while (buffs.size() > MAX_BUFFS) {
                Iterator<String> it = buffs.keySet().iterator();
                it.next();
                it.remove();
            }
        }
    }

    private static String formatRemaining(long millis) {
        long total = Math.max(0, millis / 1000);
        long h = total / 3600;
        long m = (total % 3600) / 60;
        long s = total % 60;
        if (h > 0) return h + "시간 " + m + "분";
        if (m > 0) return m + "분 " + String.format("%02d", s) + "초";
        return s + "초";
    }

    /** 화면 왼쪽 위에 버프별 남은 시간을 그린다 */
    private void renderBuffs(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
        if (buffs.isEmpty()) return;

        long now = System.currentTimeMillis();
        buffs.values().removeIf(end -> end <= now);
        if (buffs.isEmpty()) return;

        Minecraft mc = Minecraft.getInstance();
        int x = 6;
        int y = 28;
        for (Map.Entry<String, Long> e : buffs.entrySet()) {
            long remain = e.getValue() - now;
            String text = e.getKey() + "  " + formatRemaining(remain);

            // 5분 미만 노랑, 1분 미만 빨강
            int color = 0xFF55FF55;
            if (remain < 60_000) color = 0xFFFF5555;
            else if (remain < 300_000) color = 0xFFFFFF55;

            int width = mc.font.width(text);
            graphics.fill(x - 2, y - 2, x + width + 2, y + 10, 0x88000000);
            graphics.text(mc.font, text, x, y, color, true);
            y += 13;
        }
    }

    // ---------------------------------------------------------------- 도구 내구도

    /** 손에 든 도구가 내구도가 있는 아이템이면 "내구도 209 / 1561"을 돈 표시 오른쪽에 그린다 */
    private void renderDurability(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
        Minecraft mc = Minecraft.getInstance();
        Player player = mc.player;
        if (player == null) return;

        ItemStack stack = player.getMainHandItem();
        if (stack.isEmpty() || !stack.isDamageableItem()) return;

        int max = stack.getMaxDamage();
        if (max <= 0) return;
        int left = max - stack.getDamageValue();
        double ratio = (double) left / max;

        // 30% 이하 노랑, 10% 이하 빨강
        int color = 0xFF55FF55;
        if (ratio <= 0.10) color = 0xFFFF5555;
        else if (ratio <= 0.30) color = 0xFFFFFF55;

        String text = "내구도 " + left + " / " + max;
        int width = mc.font.width(text);

        // 화면 아래, 돈 표시 바로 위: 가운데에서 오른쪽으로 100칸(돈 표시 왼쪽 끝, 배고픔 바 오른쪽 끝보다 바깥),
        // 돈 첫째 줄(아래에서 27칸)보다 13칸 위
        int screenW = mc.getWindow().getGuiScaledWidth();
        int screenH = mc.getWindow().getGuiScaledHeight();
        int x = screenW / 2 + 100;
        int y = screenH - 40;
        if (x + width + 2 > screenW) x = screenW - width - 2; // 화면 밖으로 나가면 왼쪽으로 당김
        graphics.fill(x - 2, y - 2, x + width + 2, y + 10, 0x88000000);
        graphics.text(mc.font, text, x, y, color, true);
    }

    // ---------------------------------------------------------------- 낚은 물고기 알림

    /**
     * 내 찌 근처에서 물고기 아이템이 나타났다. 내 것인지 아직 모르므로 알리지 않고 후보로만 둔다.
     * 이미 내 가방 개수가 늘어 있었다면(순서가 반대인 경우) 바로 확정한다.
     */
    private void addCandidate(Minecraft client, ItemStack stack, Vec3 pos) {
        Component hoverName = stack.getHoverName();
        Tier tier = judge(findStarGlyphs(hoverName));
        String name = stripStarGlyphs(hoverName.getString());

        for (Iterator<Awaiting> it = awaiting.iterator(); it.hasNext(); ) {
            Awaiting a = it.next();
            if (a.name().equals(name)) {
                it.remove();
                confirmBag(client, stack, name, tier, a.delta(), a.total());
                return;
            }
        }
        candidates.add(new Candidate(stack, name, tier, tickCounter + CANDIDATE_TICKS, pos));
    }

    /** 가방 개수만 알고 아이템은 못 찾은 경우: 이름과 총 개수만 표시 (등급 모름) */
    private void announceBagOnly(Minecraft client, Awaiting a) {
        if (client.player == null) return;
        trusted.remove(a.name()); // 어떤 등급이 늘었는지 모르므로 등급별 개수는 다시 가방을 열 때까지 믿지 않는다

        MutableComponent msg = Component.literal("[낚시] ").withStyle(ChatFormatting.AQUA)
                .append(Component.literal(a.name()).withStyle(ChatFormatting.WHITE));
        client.player.sendSystemMessage(msg);
    }

    /** 내 인벤토리에 물고기가 실제로 늘었을 때 (확실히 내 것): 바로 알린다 */
    private void announceOwned(Minecraft client, ItemStack stack) {
        String name = stripStarGlyphs(stack.getHoverName().getString());
        candidates.removeIf(c -> c.name().equals(name)); // 같은 물고기의 아이템 후보는 정리
        announce(client, stack, null);
    }

    /** 내 가방 개수가 늘어서 내 것으로 확정된 물고기: 등급별 개수를 올리고 알린다 */
    private void confirmBag(Minecraft client, ItemStack stack, String name, Tier tier, int delta, int total) {
        int[] t = tally.computeIfAbsent(name, k -> new int[Tier.values().length]);
        if (trusted.contains(name)) {
            t[tier.ordinal()] += delta;
            if (sum(t) != total) trusted.remove(name);
        }
        announce(client, stack, bagSuffix(name, tier, total));
    }

    private boolean isFish(ItemStack stack) {
        ItemLore lore = stack.get(DataComponents.LORE);
        if (lore == null) return false;
        for (Component line : lore.lines()) {
            if (line.getString().contains("물고기")) return true;
        }
        return false;
    }

    private String keyOf(ItemStack s) {
        return s.getItem().toString() + "|" + s.getHoverName().getString();
    }

    // ---------------------------------------------------------------- 가방 개수

    /** 인벤토리의 물고기가 아닌 아이템 설명에서 "이름 | N개" 줄을 모아 이름별 총 개수로 만든다 (가방 아이템) */
    private Map<String, Integer> parseBagTotals(Player player) {
        // 낚시 가방 아이템(가죽 말 갑옷)만 먼저 보고, 없으면 설명에 개수가 적힌 다른 아이템도 본다
        Map<String, Integer> result = parseBagTotals(player, true);
        if (result.isEmpty()) result = parseBagTotals(player, false);
        return result;
    }

    private Map<String, Integer> parseBagTotals(Player player, boolean bagItemOnly) {
        Map<String, Integer> result = new HashMap<>();
        int size = player.getInventory().getContainerSize();
        for (int i = 0; i < size; i++) {
            ItemStack s = player.getInventory().getItem(i);
            if (s.isEmpty()) continue;
            if (bagItemOnly) {
                // 낚시 가방(가죽 말 갑옷)은 설명에 "물고기"라는 글자가 있어도 물고기로 보지 않는다
                if (!s.is(Items.LEATHER_HORSE_ARMOR)) continue;
            } else if (isFish(s)) {
                continue;
            }
            ItemLore lore = s.get(DataComponents.LORE);
            if (lore == null) continue;
            for (Component line : lore.lines()) {
                Matcher m = LORE_COUNT.matcher(line.getString());
                if (!m.find()) continue;
                String name = stripStarGlyphs(m.group(1));
                if (name.isEmpty()) continue;
                try {
                    result.putIfAbsent(name, Integer.parseInt(m.group(2)));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return result;
    }

    /** 낚시 가방은 인벤토리에 있는데 설명에서 "이름 | N개"를 하나도 못 읽었을 때 한 번만 알려 주는 안내 */
    private String bagProblem(Player player) {
        int size = player.getInventory().getContainerSize();
        for (int i = 0; i < size; i++) {
            ItemStack s = player.getInventory().getItem(i);
            if (s.isEmpty() || !s.is(Items.LEATHER_HORSE_ARMOR)) continue;

            StringBuilder sb = new StringBuilder("[진단] 낚시 가방은 찾았는데 설명에서 '이름 | 개수'를 못 읽었어요 (가방이 비어 있으면 정상). 설명: ");
            ItemLore lore = s.get(DataComponents.LORE);
            if (lore == null) {
                sb.append("(설명 없음)");
            } else {
                int n = 0;
                for (Component line : lore.lines()) {
                    if (n++ >= 6) break;
                    String t = line.getString();
                    sb.append(t.length() > 50 ? t.substring(0, 50) + "..." : t).append(" / ");
                }
            }
            return sb.toString();
        }
        return null;
    }

    private static int sum(int[] arr) {
        int s = 0;
        for (int v : arr) s += v;
        return s;
    }

    /** 가방 설명 합계가 바뀌었을 때: 방금 낚은 물고기면 그 등급을 올리고 개수와 함께 표시 */
    private void handleBag(Minecraft client, Map<String, Integer> cur) {
        if (prevBagTotals != null) {
            for (Map.Entry<String, Integer> e : cur.entrySet()) {
                String name = e.getKey();
                int now = e.getValue();
                int before = prevBagTotals.getOrDefault(name, 0);
                if (now == before) continue;

                if (now > before && watchLeft > 0) {
                    // 낚시 중에 내 가방이 늘었다 = 내가 낚은 물고기. 짝이 되는 아이템 후보를 찾는다
                    int delta = now - before;
                    // 같은 이름의 후보 중 내 찌(없으면 나)에서 가장 가까운 것을 고른다
                    Vec3 origin = lastHookPos;
                    if (origin == null && client.player != null) origin = client.player.position();
                    Candidate found = null;
                    double best = Double.MAX_VALUE;
                    for (Candidate c : candidates) {
                        if (!c.name().equals(name)) continue;
                        double d = origin == null ? 0 : c.pos().distanceToSqr(origin);
                        if (d < best) {
                            best = d;
                            found = c;
                        }
                    }
                    if (found != null) {
                        candidates.remove(found);
                        confirmBag(client, found.stack(), name, found.tier(), delta, now);
                    } else {
                        awaiting.add(new Awaiting(name, delta, now, tickCounter + CANDIDATE_TICKS));
                    }
                } else {
                    // 합계는 바뀌었는데 어떤 등급인지 모름 (판매, 요리, 옮김 등) -> 가방을 다시 열 때까지 믿지 않는다
                    trusted.remove(name);
                }
            }
            for (String name : prevBagTotals.keySet()) {
                if (!cur.containsKey(name)) trusted.remove(name);
            }
        }
        prevBagTotals = cur;
    }

    private String bagSuffix(String name, Tier tier, int total) {
        int[] t = tally.get(name);
        if (trusted.contains(name) && t != null) {
            return "가방 " + tier.label + " " + name + " " + t[tier.ordinal()] + "마리 · " + name + " 총 " + total + "마리";
        }
        return "가방 " + name + " 총 " + total + "마리 · 등급별 개수는 가방을 한 번 열면 표시";
    }

    /**
     * 가방 창(컨테이너 화면)이 열려 있으면 안의 물고기를 읽어 등급별 개수를 맞춘다.
     * 가방 설명의 합계와 모든 물고기가 일치할 때만 믿는다 (다른 상자와 헷갈리지 않게).
     */
    private void syncFromScreen(Minecraft client, Player player, Map<String, Integer> bagTotals) {
        // 가방 창 같은 컨테이너가 열려 있을 때만 (열려 있지 않으면 내 인벤토리 메뉴)
        AbstractContainerMenu menu = player.containerMenu;
        if (menu == null || menu == player.inventoryMenu) return;
        if (bagTotals.isEmpty()) return;

        Map<String, int[]> seen = new HashMap<>();
        for (Slot slot : menu.slots) {
            if (slot.container == player.getInventory()) continue; // 내 인벤토리 칸은 제외
            ItemStack st = slot.getItem();
            if (st.isEmpty() || !isFish(st)) continue;
            String name = stripStarGlyphs(st.getHoverName().getString());
            Tier tier = judge(findStarGlyphs(st.getHoverName()));
            int[] arr = seen.computeIfAbsent(name, k -> new int[Tier.values().length]);
            arr[tier.ordinal()] += st.getCount();
        }
        if (seen.isEmpty()) return;

        for (Map.Entry<String, int[]> e : seen.entrySet()) {
            Integer lore = bagTotals.get(e.getKey());
            if (lore == null || lore != sum(e.getValue())) return;
        }

        for (Map.Entry<String, int[]> e : seen.entrySet()) {
            tally.put(e.getKey(), e.getValue());
            trusted.add(e.getKey());
        }
    }

    // ---------------------------------------------------------------- 표시

    private void announce(Minecraft client, ItemStack stack, String suffix) {
        if (client.player == null) return;

        Component hoverName = stack.getHoverName();
        List<Glyph> glyphs = findStarGlyphs(hoverName);
        Tier tier = judge(glyphs);

        MutableComponent msg = Component.literal("[낚시] ").withStyle(ChatFormatting.AQUA)
                .append(hoverName.copy());

        client.player.sendSystemMessage(msg);

        if (DEBUG) {
            StringBuilder sb = new StringBuilder("[디버그] 별 글자: ");
            if (glyphs.isEmpty()) {
                sb.append("없음");
            } else {
                for (Glyph g : glyphs) {
                    sb.append(String.format("U+%04X ", g.codePoint()));
                    sb.append(g.rgb() < 0 ? "색없음" : String.format("#%06X", g.rgb()));
                    sb.append("  ");
                }
            }
            sb.append(" | 원문: ").append(hoverName.toString());
            client.player.sendSystemMessage(Component.literal(sb.toString()).withStyle(ChatFormatting.DARK_GRAY));
        }
    }

    // ---------------------------------------------------------------- 별 읽기

    private static boolean isStarGlyph(int cp) {
        // 특수 아이콘 글자(사설 영역) 또는 일반 별 글자
        return (cp >= 0xE000 && cp <= 0xF8FF) || cp == '★' || cp == '☆' || cp == 0x2B50;
    }

    /** 이름(물고기 이름 부분)에서 별 글자들을 찾는다. 설명(lore)의 아이콘은 보지 않는다. */
    private List<Glyph> findStarGlyphs(Component name) {
        List<Glyph> found = new ArrayList<>();
        name.<Object>visit((style, text) -> {
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (isStarGlyph(c)) {
                    TextColor color = style.getColor();
                    found.add(new Glyph(c, color == null ? -1 : color.getValue()));
                }
            }
            return Optional.empty();
        }, Style.EMPTY);
        return found;
    }

    private String stripStarGlyphs(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!isStarGlyph(c)) sb.append(c);
        }
        return sb.toString().trim();
    }

    /** 별 글자 코드로 등급 판정. 별 글자가 없으면 "별 없음". */
    private Tier judge(List<Glyph> glyphs) {
        if (glyphs.isEmpty()) return Tier.NONE;

        for (Glyph g : glyphs) {
            int cp = g.codePoint();
            if (cp == CODE_GOLD) return Tier.GOLD;
            if (cp == CODE_SILVER) return Tier.SILVER;
            if (cp == CODE_PURPLE || cp == CODE_PURPLE2) return Tier.PURPLE;
            if (cp == CODE_EMPTY || cp == '☆') return Tier.EMPTY;
        }
        return Tier.UNKNOWN;
    }
}
