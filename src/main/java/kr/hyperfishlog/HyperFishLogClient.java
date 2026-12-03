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
import net.minecraft.world.item.component.ItemLore;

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

    /** 낚은 물고기를 알리기 전에 가방 개수 변화를 기다리는 시간(틱) */
    private static final int HOLD_TICKS = 10;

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

    /** 낚은 직후 알림을 잠깐 붙잡아 두는 정보 (가방 개수 변화를 기다림) */
    private record Holding(ItemStack stack, String name, Tier tier, int deadline) {}

    /** 낚시 중 나타난 떨어진 아이템(ItemEntity). 아이템 내용은 몇 틱 뒤에 도착하므로 기다렸다가 확인한다. */
    private static class Pending {
        final ItemEntity entity;
        int age = 0;

        Pending(ItemEntity entity) {
            this.entity = entity;
        }
    }

    /** 직전 틱의 인벤토리: 아이템 종류(key) -> 총 개수 */
    private Map<String, Integer> prevTotals = null;
    private int watchLeft = 0;

    private final List<Pending> pending = new ArrayList<>();
    private int tickCounter = 0;
    private String lastKey = "";
    private int lastTick = -1000;

    private Holding holding = null;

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
