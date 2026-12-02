package kr.hyperfishlog;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientEntityEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 낚시로 잡은 물고기의 이름과 별 등급(별 없음/빈별/은별/금별/보라별)을 내 채팅창에만 표시하는 클라이언트 모드.
 * Minecraft 26.3 (Mojang 이름 사용)
 *
 * 하이퍼팜은 별을 "물고기 이름 바로 뒤"에 특수 아이콘 글자로 붙인다.
 * 그 글자의 색(+ 글자 모양)으로 등급을 판정한다.
 */
public class HyperFishLogClient implements ClientModInitializer {

    /** 찌가 사라진 뒤 인벤토리 변화를 기다리는 시간(틱). 20틱 = 1초 */
    private static final int WATCH_TICKS = 40;

    /** true면 별 글자의 코드/색을 채팅에 같이 보여준다 (등급 판정이 맞는지 확인용) */
    private static final boolean DEBUG = false;

    /** 별 글자 코드 -> 등급. 확인된 것만 넣었고, 나머지는 "?"로 코드를 보여준다. */
    // 별 아이콘은 글꼴 hyperfarm:item/rank 의 글자. U+E011(공백 글자)은 모든 별 물고기에 붙으므로 무시한다.
    private static final int CODE_EMPTY = 0xE003;   // 빈별: 캡처로 확인됨 (☆ 모양으로 그려짐)
    private static final int CODE_SILVER = 0xE000;  // 은별: 사용자 확인 (은별이 빈별로 나왔던 코드)
    private static final int CODE_GOLD = 0xE001;    // 금별: 순서로 추정 (미확인)
    private static final int CODE_PURPLE2 = 0xE002; // 보라별: 순서로 추정 (미확인)
    private static final int CODE_PURPLE = 0x2605;  // 보라별: 일반 ★ 글자 (사용자 확인)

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

    /** 직전 틱의 인벤토리: 아이템 종류(key) -> 총 개수 */
    private Map<String, Integer> prevTotals = null;
    private String[] prevKeys = null;
    private String[] prevLore = null;
    private String[] prevCustom = null;
    private int watchLeft = 0;

    /** [임시 진단] 낚시 가방처럼 인벤토리에 안 들어가는 경우를 알아내려고 아이템 변화를 보여준다 */
    private static final boolean BAG_DEBUG = true;

    /** 낚시 중 나타난 떨어진 아이템(ItemEntity). 아이템 내용은 몇 틱 뒤에 도착하므로 기다렸다가 확인한다. */
    private static class Pending {
        final ItemEntity entity;
        int age = 0;

        Pending(ItemEntity entity) {
            this.entity = entity;
        }
    }

    private final List<Pending> pending = new ArrayList<>();
    private int tickCounter = 0;
    private String lastKey = "";
    private int lastTick = -1000;

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);

        // 낚시 중(또는 직후)에 떨어진 아이템이 나타나면 기록해 둔다 (낚시 가방에 바로 들어가는 경우 대비)
        ClientEntityEvents.ENTITY_LOAD.register((entity, world) -> {
            if (entity instanceof ItemEntity itemEntity && watchLeft > 0) {
                pending.add(new Pending(itemEntity));
            }
        });
    }

    /** 같은 물고기를 2초 안에 두 번 알리지 않는다 (아이템 엔티티 + 인벤토리 변화 중복 방지) */
    private void announceOnce(Minecraft client, ItemStack stack) {
        String key = keyOf(stack);
        if (key.equals(lastKey) && tickCounter - lastTick < 40) return;
        lastKey = key;
        lastTick = tickCounter;
        announce(client, stack);
    }

    /**
     * 매 틱마다 인벤토리의 아이템 종류별 총 개수를 직전 틱과 비교한다.
     * 낚시 중(찌가 있음)이거나 찌가 사라진 직후 WATCH_TICKS 동안 "물고기" 아이템이 늘어나면 낚은 것으로 본다.
     * 슬롯 위치가 아니라 총 개수로 비교하므로 인벤토리 안에서 옮기는 것은 무시되고,
     * 찌가 사라지기 전/후 언제 받아도, 바로 다시 던져도 놓치지 않는다.
     */
    private void onTick(Minecraft client) {
        Player player = client.player;
        if (player == null) {
            reset();
            return;
        }

        if (player.fishing != null) {
            watchLeft = WATCH_TICKS;
        } else if (watchLeft > 0) {
            watchLeft--;
        }
        boolean inWindow = watchLeft > 0;
        tickCounter++;

        // 떨어진 아이템의 내용이 도착하면 물고기인지 확인해서 알린다
        for (java.util.Iterator<Pending> it = pending.iterator(); it.hasNext(); ) {
            Pending p = it.next();
            p.age++;
            ItemStack st = p.entity.getItem();
            if (!st.isEmpty()) {
                if (isFish(st)) {
                    announceOnce(client, st.copy());
                }
                it.remove();
            } else if (p.age > 20 || p.entity.isRemoved()) {
                it.remove();
            }
        }

        Map<String, Integer> totals = new HashMap<>();
        Map<String, ItemStack> stacks = new HashMap<>();
        int size = player.getInventory().getContainerSize();
        String[] keys = new String[size];
        String[] lores = new String[size];
        String[] customs = new String[size];
        for (int i = 0; i < size; i++) {
            ItemStack s = player.getInventory().getItem(i);
            keys[i] = "";
            lores[i] = "";
            customs[i] = "";
            if (s.isEmpty()) continue;
            String key = keyOf(s);
            keys[i] = key;
            lores[i] = loreOf(s);
            customs[i] = String.valueOf(s.get(DataComponents.CUSTOM_DATA));
            totals.merge(key, s.getCount(), Integer::sum);
            stacks.putIfAbsent(key, s);
        }

        // [임시 진단] 낚시 중 같은 아이템의 설명/데이터가 바뀌면(낚시 가방 등) 무엇이 바뀌었는지 채팅에 보여준다
        if (BAG_DEBUG && inWindow && prevKeys != null && prevKeys.length == size) {
            int shown = 0;
            for (int i = 0; i < size && shown < 3; i++) {
                if (keys[i].isEmpty() || !keys[i].equals(prevKeys[i])) continue;
                boolean loreChanged = !lores[i].equals(prevLore[i]);
                boolean dataChanged = !customs[i].equals(prevCustom[i]);
                if (!loreChanged && !dataChanged) continue;
                shown++;
                reportChange(client, i, player.getInventory().getItem(i),
                        prevLore[i], lores[i], prevCustom[i], customs[i], loreChanged, dataChanged);
            }
        }
        prevKeys = keys;
        prevLore = lores;
        prevCustom = customs;

        if (prevTotals != null && inWindow) {
            for (Map.Entry<String, Integer> e : totals.entrySet()) {
                int before = prevTotals.getOrDefault(e.getKey(), 0);
                if (e.getValue() > before) {
                    ItemStack st = stacks.get(e.getKey());
                    if (st != null && isFish(st)) {
                        announceOnce(client, st.copy());
                    }
                }
            }
        }
        prevTotals = totals;
    }

    private void reset() {
        prevTotals = null;
        prevKeys = null;
        prevLore = null;
        prevCustom = null;
        pending.clear();
        watchLeft = 0;
    }

    private String loreOf(ItemStack s) {
        ItemLore lore = s.get(DataComponents.LORE);
        if (lore == null) return "";
        StringBuilder sb = new StringBuilder();
        for (Component line : lore.lines()) {
            sb.append(line.getString()).append('\n');
        }
        return sb.toString();
    }

    private static String cut(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "..." : s;
    }

    /** [임시 진단] 어느 슬롯의 어떤 줄이 바뀌었는지 채팅에 표시 */
    private void reportChange(Minecraft client, int slot, ItemStack stack,
                              String loreBefore, String loreAfter,
                              String dataBefore, String dataAfter,
                              boolean loreChanged, boolean dataChanged) {
        if (client.player == null) return;

        client.player.sendSystemMessage(Component.literal(
                "[가방변화] 슬롯 " + slot + " : " + stack.getHoverName().getString()).withStyle(ChatFormatting.YELLOW));

        if (loreChanged) {
            List<String> before = List.of(loreBefore.split("\n"));
            List<String> after = List.of(loreAfter.split("\n"));
            int n = 0;
            for (String line : before) {
                if (!after.contains(line) && !line.isBlank() && n++ < 6) {
                    client.player.sendSystemMessage(Component.literal("  - " + cut(line, 80)).withStyle(ChatFormatting.RED));
                }
            }
            n = 0;
            for (String line : after) {
                if (!before.contains(line) && !line.isBlank() && n++ < 6) {
                    client.player.sendSystemMessage(Component.literal("  + " + cut(line, 80)).withStyle(ChatFormatting.GREEN));
                }
            }
        }
        if (dataChanged) {
            client.player.sendSystemMessage(Component.literal(
                    "  데이터 전: " + cut(dataBefore, 160)).withStyle(ChatFormatting.RED));
            client.player.sendSystemMessage(Component.literal(
                    "  데이터 후: " + cut(dataAfter, 160)).withStyle(ChatFormatting.GREEN));
        }
    }

    /** 설명(lore)에 "물고기"가 적혀 있으면 물고기 아이템 */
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

    // ---------------------------------------------------------------- 표시

    private void announce(Minecraft client, ItemStack stack) {
        if (client.player == null) return;

        Component hoverName = stack.getHoverName();
        List<Glyph> glyphs = findStarGlyphs(hoverName);
        Tier tier = judge(glyphs);
        String cleanName = stripStarGlyphs(hoverName.getString());

        MutableComponent msg = Component.literal("[낚시] ").withStyle(ChatFormatting.AQUA)
                .append(hoverName.copy());

        if (tier == Tier.NONE) {
            msg.append(Component.literal("  " + tier.label).withStyle(tier.color));
        } else if (tier == Tier.UNKNOWN) {
            // 아직 모르는 별 글자: 코드를 보여줘서 나중에 등록할 수 있게 한다
            StringBuilder codes = new StringBuilder();
            for (Glyph g : glyphs) {
                codes.append(String.format("U+%04X ", g.codePoint()));
            }
            msg.append(Component.literal("  별 ? (" + codes.toString().trim() + ")").withStyle(tier.color));
        } else {
            // 별 아이콘은 이름 옆에 이미 그대로 나오므로 등급 이름만 덧붙인다
            msg.append(Component.literal("  " + tier.label).withStyle(tier.color));
        }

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

    /** 별 글자의 색으로 등급 판정. 별 글자가 없으면 "별 없음". */
    private Tier judge(List<Glyph> glyphs) {
        if (glyphs.isEmpty()) return Tier.NONE;

        // 글자 코드로 판정 (색은 모두 흰색이라 구분 불가)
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
