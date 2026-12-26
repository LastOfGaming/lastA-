package tr.oyunai;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.tag.TagKey;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.MutableText;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Oyun içi yapay zeka yardımcısı. Sadece sen görürsün: komutlar istemcide kalır, cevaplar ekrandaki panele yazılır.
 * Bulut (Gemini / Claude / OpenAI uyumlu) ve yerel (Ollama) model, kota bitince otomatik model değişimi,
 * Minecraft Wiki araması, kesin hesap makinesi, tarif paneli, nokta defteri, hatırlatıcı, oyuncu sohbet kaydı.
 */
public class OyunAI implements ClientModInitializer {

    static final Gson GSON = new Gson();
    static final Map<String, String> cfg = new LinkedHashMap<>();
    static final Map<String, String> DEF = new LinkedHashMap<>();
    static final Set<String> tracked = new LinkedHashSet<>();
    static final List<String[]> hist = new ArrayList<>();
    static final List<String[]> qa = new ArrayList<>();
    static final Pattern TARIF = Pattern.compile("\\[\\[\\s*tarif\\s*:\\s*([A-Za-z0-9_:./ -]+?)\\s*\\]\\]");
    static final Pattern ESYA = Pattern.compile("\\[\\[\\s*esya\\s*:\\s*([a-z0-9_:/.-]+?)(?:\\s*x\\s*(\\d+))?\\s*\\]\\]");
    static final Pattern ARA = Pattern.compile("\\[\\[\\s*ara\\s*:\\s*([^\\]]+?)\\s*\\]\\]");
    static final Pattern HESAP = Pattern.compile("\\{\\{(.+?)\\}\\}");
    static final Pattern NUM = Pattern.compile("\\d+(?:[.,]\\d+)?");
    static final Pattern RESLINE = Pattern.compile("(?iu)^\\s*(sonuç|sonuc|toplam|cevap|eksik|hedef|=)");
    static final Set<String> CORNERS = Set.of("sag-ust", "sag-alt", "sol-ust", "sol-alt");
    static volatile boolean pending = false;
    static Panel panel;                 // tarif paneli
    static Ans ans;                     // cevap paneli
    static Map<String, List<JsonObject>> idx;
    static String piglinCache;
    static boolean searchOff = false;   // arama bu hesapta kullanılamıyorsa oturum boyunca kapat
    static String lastModel = "";
    static KeyBinding kUp, kDown, kHide;

    static class ApiEx extends Exception {
        final int code;
        ApiEx(int code, String m) { super(m); this.code = code; }
    }

    static class Rcp {
        String label;
        int kind;                       // 0 = 3x3 ızgara, 1/2 = sadece dolu hücreler
        List<Item>[] cells;
        Item result;
        int count = 1;
        @SuppressWarnings("unchecked")
        Rcp() { cells = (List<Item>[]) new List[9]; }
    }

    static class Panel {
        List<Rcp> list = new ArrayList<>();
        long start = System.currentTimeMillis();
    }

    static class Ans {
        List<Text> paras = new ArrayList<>();
        List<ItemStack> icons = new ArrayList<>();
        long start = System.currentTimeMillis();
        int scroll = 0;
        List<OrderedText> cache;
        int cacheW = -1;
    }

    static class Rem {
        long due;
        String text;
        Rem(long d, String t) { due = d; text = t; }
    }

    static final List<Rem> rems = new ArrayList<>();

    // ---------------------------------------------------------------- başlangıç

    @Override
    public void onInitializeClient() {
        load();
        kUp = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.oyunai.yukari", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_PAGE_UP, "category.oyunai"));
        kDown = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.oyunai.asagi", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_PAGE_DOWN, "category.oyunai"));
        kHide = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.oyunai.gizle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_UNKNOWN, "category.oyunai"));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (kUp.wasPressed()) scroll(-3);
            while (kDown.wasPressed()) scroll(3);
            while (kHide.wasPressed()) { ans = null; panel = null; }
            checkReminders();
        });
        ClientReceiveMessageEvents.GAME.register((msg, overlay) -> {
            if (!overlay) maybeLog(msg.getString());
        });
        ClientReceiveMessageEvents.CHAT.register((msg, signed, sender, params, ts) -> maybeLog(msg.getString()));
        HudRenderCallback.EVENT.register((ctx, tc) -> render(ctx));
        ClientCommandRegistrationCallback.EVENT.register((d, ra) -> {
            d.register(root("ai"));
            d.register(root("yz"));
        });
    }

    static String w(com.mojang.brigadier.context.CommandContext<FabricClientCommandSource> c, String n) { return StringArgumentType.getString(c, n); }

    static LiteralArgumentBuilder<FabricClientCommandSource> lit(String s) { return ClientCommandManager.literal(s); }

    static LiteralArgumentBuilder<FabricClientCommandSource> numCmd(String name, String key, int min, int max, String okMsg) {
        return lit(name).then(ClientCommandManager.argument("n", IntegerArgumentType.integer(min, max)).executes(c -> {
            cfg.put(key, String.valueOf(IntegerArgumentType.getInteger(c, "n")));
            save();
            chat("§7[AI] " + okMsg + ": " + cfg.get(key));
            preview(key);
            return 1;
        }));
    }

    static LiteralArgumentBuilder<FabricClientCommandSource> cornerCmd(String key) {
        return lit("konum").then(ClientCommandManager.argument("k", StringArgumentType.word()).executes(c -> {
            String v = w(c, "k").toLowerCase(Locale.ROOT);
            if (!CORNERS.contains(v)) { chat("§c[AI] Seçenekler: sag-ust, sag-alt, sol-ust, sol-alt"); return 0; }
            cfg.put(key, v); save(); chat("§7[AI] Konum: " + v); preview(key); return 1;
        }));
    }

    static LiteralArgumentBuilder<FabricClientCommandSource> onOff(String name, String key, String onMsg, String offMsg) {
        return lit(name)
                .then(lit("ac").executes(c -> { cfg.put(key, "true"); save(); chat("§7[AI] " + onMsg); return 1; }))
                .then(lit("kapat").executes(c -> { cfg.put(key, "false"); save(); chat("§7[AI] " + offMsg); return 1; }));
    }

    static void preview(String key) {
        if (key.startsWith("panel_")) {
            setAns("Önizleme", "Cevap paneli burada görünür.\nSonuç: {{ceil(1000/64)}} stack\nUzun cevaplarda PageUp ve PageDown ile kaydır.", 0, new ArrayList<>());
        } else if (key.startsWith("tarif_")) {
            showRecipe("minecraft:stick", false);
        }
    }

    static LiteralArgumentBuilder<FabricClientCommandSource> root(String name) {
        return lit(name)
                .executes(c -> { help(); return 1; })
                .then(lit("tarif").then(ClientCommandManager.argument("esya", StringArgumentType.greedyString()).executes(c -> {
                    showRecipe(w(c, "esya"), true); return 1;
                })))
                .then(lit("eksik").then(ClientCommandManager.argument("esya", StringArgumentType.greedyString()).executes(c -> {
                    eksik(w(c, "esya")); return 1;
                })))
                .then(lit("hesap").then(ClientCommandManager.argument("ifade", StringArgumentType.greedyString()).executes(c -> {
                    hesap(w(c, "ifade")); return 1;
                })))
                .then(lit("sifirla").executes(c -> { hist.clear(); chat("§7[AI] Konuşma hafızası silindi."); return 1; }))
                .then(lit("temizle").executes(c -> { ans = null; panel = null; return 1; }))
                .then(lit("yukle").executes(c -> { load(); chat("§7[AI] Ayar dosyası yeniden okundu."); return 1; }))
                .then(lit("durum").executes(c -> { durum(); return 1; }))
                .then(lit("gecmis").executes(c -> { gecmis(5); return 1; })
                        .then(ClientCommandManager.argument("n", IntegerArgumentType.integer(1, 20)).executes(c -> {
                            gecmis(IntegerArgumentType.getInteger(c, "n")); return 1;
                        })))
                .then(lit("kaydir")
                        .then(lit("yukari").executes(c -> { scroll(-3); return 1; }))
                        .then(lit("asagi").executes(c -> { scroll(3); return 1; })))
                .then(lit("saglayici").then(ClientCommandManager.argument("ad", StringArgumentType.word()).executes(c -> {
                    String v = w(c, "ad").toLowerCase(Locale.ROOT);
                    if (!Set.of("gemini", "anthropic", "openai", "ollama").contains(v)) {
                        chat("§c[AI] Seçenekler: gemini, anthropic, openai, ollama"); return 0;
                    }
                    cfg.put("saglayici", v); save(); chat("§7[AI] Ana sağlayıcı: " + v); return 1;
                })))
                .then(lit("yedek").then(ClientCommandManager.argument("ad", StringArgumentType.word()).executes(c -> {
                    String v = w(c, "ad").toLowerCase(Locale.ROOT);
                    if (!Set.of("gemini", "anthropic", "openai", "ollama", "yok").contains(v)) {
                        chat("§c[AI] Seçenekler: gemini, anthropic, openai, ollama, yok"); return 0;
                    }
                    cfg.put("yedek", v); save(); chat("§7[AI] Yedek sağlayıcı: " + v); return 1;
                })))
                .then(lit("model").then(ClientCommandManager.argument("ad", StringArgumentType.greedyString()).executes(c -> {
                    String p = cfg.get("saglayici");
                    cfg.put("model_" + p, w(c, "ad").trim()); save();
                    chat("§7[AI] " + p + " modeli: " + cfg.get("model_" + p)); return 1;
                })))
                .then(lit("hizli").executes(c -> {
                    String f = firstModel();
                    cfg.put("model_gemini", f); cfg.put("saglayici", "gemini"); save();
                    chat("§7[AI] Hızlı mod: " + f + " (listedeki en çok kotalı model)"); return 1;
                }))
                .then(lit("guclu").executes(c -> {
                    cfg.put("model_gemini", cfg.get("model_guclu")); cfg.put("saglayici", "gemini"); save();
                    chat("§7[AI] Güçlü mod: " + cfg.get("model_gemini")); return 1;
                }))
                .then(lit("modeller").executes(c -> {
                    chat("§7[AI] Sıra (en çok kotalıdan başlar): " + cfg.get("model_listesi"));
                    chat("§7Kota dolarsa sıradaki modele otomatik geçer. Güçlü model: " + cfg.get("model_guclu")); return 1;
                }))
                .then(lit("modelsira").then(ClientCommandManager.argument("liste", StringArgumentType.greedyString()).executes(c -> {
                    String v = w(c, "liste").replace(" ", "");
                    if (v.isEmpty()) return 0;
                    cfg.put("model_listesi", v); save(); chat("§7[AI] Model sırası: " + v); return 1;
                })))
                .then(onOff("internet", "internet", "İnternette arama açık (Gemini ve Claude'da çalışır).", "İnternette arama kapalı."))
                .then(onOff("wiki", "wiki", "Minecraft Wiki araması açık (arama kapalıyken devreye girer).", "Wiki araması kapalı."))
                .then(onOff("ses", "ses", "Cevap sesi açık.", "Cevap sesi kapalı."))
                .then(onOff("otomatiktarif", "otomatik_tarif", "Sorunda tarif/craft/yapılır geçerse tarif paneli açılır.", "Tarif paneli sadece /ai tarif ile açılır."))
                .then(lit("panel")
                        .then(onOff("goster", "panel", "Cevap paneli açık.", "Cevap paneli kapalı, cevaplar sohbete yazılır."))
                        .then(cornerCmd("panel_konum"))
                        .then(numCmd("x", "panel_x", 0, 3000, "Kenardan yatay boşluk"))
                        .then(numCmd("y", "panel_y", 0, 3000, "Kenardan dikey boşluk"))
                        .then(numCmd("genislik", "panel_gen", 80, 900, "Genişlik"))
                        .then(numCmd("yukseklik", "panel_yuk", 40, 900, "En çok yükseklik"))
                        .then(numCmd("yazi", "panel_yazi", 60, 300, "Yazı boyutu (yüzde)"))
                        .then(numCmd("sure", "panel_sure", 0, 3600, "Görünme süresi (sn, 0 = hep)"))
                        .then(lit("sifirla").executes(c -> {
                            for (Map.Entry<String, String> e : DEF.entrySet()) if (e.getKey().startsWith("panel_")) cfg.put(e.getKey(), e.getValue());
                            save(); chat("§7[AI] Panel ayarları varsayılana döndü."); preview("panel_x"); return 1;
                        }))
                        .then(lit("dene").executes(c -> { preview("panel_x"); return 1; })))
                .then(lit("tarifpanel")
                        .then(cornerCmd("tarif_konum"))
                        .then(numCmd("x", "tarif_x", 0, 3000, "Kenardan yatay boşluk"))
                        .then(numCmd("y", "tarif_y", 0, 3000, "Kenardan dikey boşluk"))
                        .then(lit("dene").executes(c -> { preview("tarif_x"); return 1; })))
                .then(lit("kisaltma")
                        .then(lit("ekle").then(ClientCommandManager.argument("k", StringArgumentType.word())
                                .then(ClientCommandManager.argument("a", StringArgumentType.greedyString()).executes(c -> {
                                    Map<String, String> m = abbr();
                                    m.put(w(c, "k").replaceAll("[|>]", ""), w(c, "a").replaceAll("[|>\\n]", " ").trim());
                                    saveAbbr(m); chat("§7[AI] Kısaltma kaydedildi: " + w(c, "k") + " = " + w(c, "a")); return 1;
                                }))))
                        .then(lit("sil").then(ClientCommandManager.argument("k", StringArgumentType.word()).executes(c -> {
                            Map<String, String> m = abbr();
                            m.remove(w(c, "k")); saveAbbr(m); chat("§7[AI] Silindi: " + w(c, "k")); return 1;
                        })))
                        .then(lit("liste").executes(c -> {
                            Map<String, String> m = abbr();
                            chat("§7[AI] Kısaltmalar: " + (m.isEmpty() ? "yok" : m.toString())); return 1;
                        })))
                .then(lit("nokta")
                        .then(lit("ekle").then(ClientCommandManager.argument("ad", StringArgumentType.word()).executes(c -> {
                            nokta("ekle", w(c, "ad")); return 1;
                        })))
                        .then(lit("sil").then(ClientCommandManager.argument("ad", StringArgumentType.word()).executes(c -> {
                            nokta("sil", w(c, "ad")); return 1;
                        })))
                        .then(lit("git").then(ClientCommandManager.argument("ad", StringArgumentType.word()).executes(c -> {
                            nokta("git", w(c, "ad")); return 1;
                        })))
                        .then(lit("liste").executes(c -> { nokta("liste", ""); return 1; })))
                .then(lit("hatirlat")
                        .then(lit("liste").executes(c -> {
                            if (rems.isEmpty()) { chat("§7[AI] Hatırlatma yok."); return 1; }
                            for (Rem r : rems) chat("§7• " + Math.max(0, (r.due - System.currentTimeMillis()) / 60000) + " dk sonra: " + r.text);
                            return 1;
                        }))
                        .then(lit("sil").executes(c -> { rems.clear(); chat("§7[AI] Hatırlatmalar silindi."); return 1; }))
                        .then(ClientCommandManager.argument("dk", IntegerArgumentType.integer(1, 1440))
                                .then(ClientCommandManager.argument("mesaj", StringArgumentType.greedyString()).executes(c -> {
                                    int dk = IntegerArgumentType.getInteger(c, "dk");
                                    rems.add(new Rem(System.currentTimeMillis() + dk * 60000L, w(c, "mesaj")));
                                    chat("§7[AI] " + dk + " dk sonra hatırlatacağım (oyunu kapatırsan silinir)."); return 1;
                                }))))
                .then(lit("kayit")
                        .then(lit("ekle").then(ClientCommandManager.argument("oyuncu", StringArgumentType.word()).executes(c -> {
                            String n = clean(w(c, "oyuncu")).toLowerCase(Locale.ROOT);
                            if (n.isEmpty()) return 0;
                            tracked.add(n); saveTracked(); save();
                            chat("§7[AI] " + n + " sohbeti kaydedilecek (dosya: config/oyunai/kayit/" + n + ".txt)."); return 1;
                        })))
                        .then(lit("cikar").then(ClientCommandManager.argument("oyuncu", StringArgumentType.word()).executes(c -> {
                            String n = clean(w(c, "oyuncu")).toLowerCase(Locale.ROOT);
                            tracked.remove(n); saveTracked(); save();
                            chat("§7[AI] " + n + " kaydı durduruldu (eski kayıt dosyası silinmedi)."); return 1;
                        })))
                        .then(lit("liste").executes(c -> {
                            chat("§7[AI] Kaydedilen oyuncular: " + (tracked.isEmpty() ? "yok" : String.join(", ", tracked))); return 1;
                        }))
                        .then(lit("oku").then(ClientCommandManager.argument("oyuncu", StringArgumentType.word())
                                .executes(c -> { oku(w(c, "oyuncu"), 10); return 1; })
                                .then(ClientCommandManager.argument("n", IntegerArgumentType.integer(1, 50)).executes(c -> {
                                    oku(w(c, "oyuncu"), IntegerArgumentType.getInteger(c, "n")); return 1;
                                })))))
                .then(lit("ozet").then(ClientCommandManager.argument("oyuncu", StringArgumentType.word()).executes(c -> {
                    ozet(w(c, "oyuncu")); return 1;
                })))
                .then(ClientCommandManager.argument("soru", StringArgumentType.greedyString()).executes(c -> {
                    ask(w(c, "soru"), true); return 1;
                }));
    }

    static void help() {
        chat("§b[AI] §fKullanım: §e/ai <soru>§f (kısayol /yz). Cevap sağdaki panelde görünür.");
        chat("§7Soru: /ai <soru> · /ai tarif <eşya> · /ai eksik <eşya> [adet] · /ai hesap <ifade>");
        chat("§7Modeller: /ai hizli · /ai guclu · /ai model <ad> · /ai modeller · /ai modelsira a,b,c");
        chat("§7Sağlayıcı: /ai saglayici <ad> · /ai yedek <ad|yok> · /ai internet ac|kapat · /ai wiki ac|kapat");
        chat("§7Panel: /ai panel konum|x|y|genislik|yukseklik|yazi|sure · /ai panel dene|sifirla|goster ac|kapat");
        chat("§7Tarif paneli: /ai tarifpanel konum|x|y · /ai otomatiktarif ac|kapat");
        chat("§7Diğer: /ai kisaltma ekle|sil|liste · /ai nokta ekle|sil|git|liste · /ai hatirlat <dk> <mesaj>");
        chat("§7/ai gecmis · /ai temizle · /ai sifirla · /ai durum · /ai ses ac|kapat · PageUp/PageDown: kaydır");
        chat("§7/ai kayit ekle|cikar|liste|oku · /ai ozet <oyuncu>");
    }

    static void durum() {
        String p = cfg.get("saglayici");
        chat("§b[AI] §fAna: §e" + p + " §f(" + cfg.get("model_" + p) + ")  Yedek: §e" + cfg.get("yedek"));
        chat("§7Model sırası: " + cfg.get("model_listesi"));
        chat("§7Arama: " + cfg.get("internet") + (searchOff ? " (hesapta kapalı, wiki kullanılıyor)" : "") + " · Wiki: " + cfg.get("wiki")
                + " · Anahtarlar: gemini=" + yn("anahtar_gemini") + " anthropic=" + yn("anahtar_anthropic") + " openai=" + yn("anahtar_openai"));
        chat("§7Kayıt: " + (tracked.isEmpty() ? "yok" : String.join(", ", tracked)) + " · Hafıza: " + hist.size() / 2 + " tur");
    }

    static String yn(String k) { String v = cfg.get(k); return (v != null && !v.isBlank()) ? "var" : "yok"; }

    // ---------------------------------------------------------------- ayar dosyası

    static Path dir() { return FabricLoader.getInstance().getConfigDir().resolve("oyunai"); }
    static Path file() { return FabricLoader.getInstance().getConfigDir().resolve("oyunai.txt"); }

    static void defaults() {
        cfg.clear();
        cfg.put("saglayici", "gemini");
        cfg.put("yedek", "ollama");
        cfg.put("internet", "true");
        cfg.put("wiki", "true");
        cfg.put("ses", "true");
        cfg.put("otomatik_tarif", "true");
        cfg.put("model_gemini", "gemini-3.5-flash-lite");
        cfg.put("model_listesi", "gemini-3.5-flash-lite,gemini-3.8-flash,gemini-4-hydrogen");
        cfg.put("model_guclu", "gemini-3.8-flash");
        cfg.put("model_anthropic", "claude-haiku-5-5");
        cfg.put("model_openai", "gpt-4o-mini");
        cfg.put("model_ollama", "llama3.2");
        cfg.put("url_openai", "https://api.openai.com/v1");
        cfg.put("url_ollama", "http://localhost:11434");
        cfg.put("panel", "true");
        cfg.put("panel_konum", "sag-ust");
        cfg.put("panel_x", "6");
        cfg.put("panel_y", "30");
        cfg.put("panel_gen", "190");
        cfg.put("panel_yuk", "220");
        cfg.put("panel_yazi", "115");
        cfg.put("panel_sure", "90");
        cfg.put("tarif_konum", "sol-ust");
        cfg.put("tarif_x", "6");
        cfg.put("tarif_y", "6");
        cfg.put("kisaltmalar", "");
        cfg.put("anahtar_gemini", "");
        cfg.put("anahtar_anthropic", "");
        cfg.put("anahtar_openai", "");
        cfg.put("kayit", "");
        DEF.clear();
        DEF.putAll(cfg);
    }

    static void load() {
        defaults();
        try {
            if (Files.exists(file())) {
                for (String l : Files.readAllLines(file())) {
                    l = l.trim();
                    if (l.isEmpty() || l.startsWith("#") || !l.contains("=")) continue;
                    String k = l.substring(0, l.indexOf('=')).trim();
                    String v = l.substring(l.indexOf('=') + 1).trim();
                    if (cfg.containsKey(k)) cfg.put(k, v);
                }
            }
        } catch (IOException ignored) {
        }
        tracked.clear();
        for (String n : cfg.get("kayit").split(",")) { n = clean(n); if (!n.isEmpty()) tracked.add(n.toLowerCase(Locale.ROOT)); }
        save();
    }

    static void saveTracked() { cfg.put("kayit", String.join(",", tracked)); }

    static void save() {
        try {
            List<String> L = new ArrayList<>();
            L.add("# Oyun AI ayarları. Anahtarları buraya yaz, kimseyle paylaşma, GitHub'a yükleme.");
            L.add("# saglayici/yedek: gemini | anthropic | openai | ollama (yedek: yok da olur)");
            L.add("# panel_konum / tarif_konum: sag-ust | sag-alt | sol-ust | sol-alt");
            for (Map.Entry<String, String> e : cfg.entrySet()) L.add(e.getKey() + "=" + e.getValue());
            Files.createDirectories(file().getParent());
            Files.write(file(), L);
        } catch (IOException ignored) {
        }
    }

    static int ci(String k, int def) {
        try { return Integer.parseInt(cfg.get(k).trim()); } catch (Exception e) { return def; }
    }

    static String clean(String s) { return s == null ? "" : s.replaceAll("[^A-Za-z0-9_]", ""); }

    static String firstModel() {
        for (String x : cfg.get("model_listesi").split(",")) if (!x.trim().isEmpty()) return x.trim();
        return cfg.get("model_gemini");
    }

    // ---------------------------------------------------------------- kısaltmalar

    static Map<String, String> abbr() {
        Map<String, String> m = new LinkedHashMap<>();
        for (String p : cfg.get("kisaltmalar").split("\\|")) {
            int i = p.indexOf('>');
            if (i > 0) m.put(p.substring(0, i).trim(), p.substring(i + 1).trim());
        }
        return m;
    }

    static void saveAbbr(Map<String, String> m) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : m.entrySet()) {
            if (sb.length() > 0) sb.append('|');
            sb.append(e.getKey()).append('>').append(e.getValue());
        }
        cfg.put("kisaltmalar", sb.toString());
        save();
    }

    // ---------------------------------------------------------------- sohbet çıkışı (kısa bildirimler)

    static void chat(String legacy) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.inGameHud == null) return;
        mc.inGameHud.getChatHud().addMessage(Text.literal(legacy));
    }

    static String strip(String s) {
        return s.replace("**", "").replace("__", "").replace("`", "")
                .replaceAll("(?m)^#+\\s*", "").replaceAll("(?m)^\\s*[-*]\\s+", "• ").trim();
    }

    static boolean asksRecipe(String q) {
        String l = q.toLowerCase(Locale.forLanguageTag("tr"));
        return l.contains("tarif") || l.contains("craft") || l.contains("yapılır") || l.contains("yapilir")
                || l.contains("yapımı") || l.contains("nasıl yapı") || l.contains("nasil yapi") || l.contains("recipe");
    }

    static boolean asksInv(String q) {
        String l = q.toLowerCase(Locale.forLanguageTag("tr"));
        return l.contains("envanter") || l.contains("elimde") || l.contains("bende") || l.contains("eksik")
                || l.contains("yeter") || l.contains("yapabilir") || l.contains("kaç tane") || l.contains("sandığım");
    }

    static boolean asksPts(String q) {
        String l = q.toLowerCase(Locale.forLanguageTag("tr"));
        return l.contains("nokta") || l.contains("koordinat") || l.contains("eve") || l.contains("gid") || l.contains("yön")
                || l.contains("nerede") || l.contains("uzak");
    }

    // ---------------------------------------------------------------- soru sorma

    static boolean useWiki() {
        boolean net = "true".equals(cfg.get("internet"));
        return "true".equals(cfg.get("wiki")) && (!net || searchOff);
    }

    static String systemPrompt(MinecraftClient mc, String q, boolean wiki) {
        boolean net = "true".equals(cfg.get("internet")) && !searchOff;
        String dim = "?", held = "boş";
        try {
            if (mc.world != null) dim = mc.world.getRegistryKey().getValue().getPath();
            if (mc.player != null && !mc.player.getMainHandStack().isEmpty())
                held = Registries.ITEM.getId(mc.player.getMainHandStack().getItem()).toString();
        } catch (RuntimeException ignored) {
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Sen oyuncunun Minecraft Java Edition (sürüm 1.21.6) yardımcısısın. Sadece oyuncu seni görüyor. ")
                .append("Türkçe, kısa ve net yaz: en fazla 8 kısa satır. Markdown kullanma (yıldız, diyez, kod bloğu yok). ")
                .append("Oyunla ilgili her şeyi cevapla: craft, eşya edinme, mob, köylü ve piglin takasları, redstone, büyü, biyom, komut. ")
                .append("SAYISAL HESAP: Sonucu kendin hesaplama. Sonucun yazılacağı yere {{ifade}} yaz, oyun doğru sonucu yerine koyar. ")
                .append("Örnek: 1000 demir için {{ceil(1000/64)}} stack. İfadede sadece sayı (ondalık nokta ile), + - * / % ^ ( ), ")
                .append("ceil floor round sqrt abs min max ve sabitler stack=64, sandik=1728, dsandik=3456, shulker=1728 kullan. ")
                .append("Sonuç satırını 'Sonuç:' ile başlat. ")
                .append("EŞYA LİSTESİ: Malzeme listesi veriyorsan cevabın sonuna her eşya için [[esya:minecraft:diamond x3]] yaz ")
                .append("(id İngilizce, adet isteğe bağlı, en fazla 8). ")
                .append("TARİF: SADECE oyuncu açıkça bir eşyanın craft, fırın veya taş kesici tarifini sorarsa cevabın sonuna ")
                .append("[[tarif:minecraft:esya_id]] yaz (en fazla bir tane). Başka hiçbir durumda bu etiketi yazma. ")
                .append("Emin olmadığın bilgiyi uydurma, emin olmadığını söyle. ");
        if (wiki) sb.append("Güncel veya emin olmadığın oyun bilgisi için önce SADECE [[ara:ingilizce arama terimi]] yaz (başka hiçbir şey yazma); ")
                .append("sana Minecraft Wiki sonuçlarını göndereceğim. ");
        else if (net) sb.append("Güncel veya emin olmadığın konularda internette ara. ");
        sb.append("\nOyuncu durumu: boyut=").append(dim).append(", elindeki=").append(held).append(".");
        Map<String, String> ab = abbr();
        if (!ab.isEmpty()) {
            sb.append("\nOyuncunun kısaltmaları (soruda bunları aç): ");
            for (Map.Entry<String, String> e : ab.entrySet()) sb.append(e.getKey()).append(" = ").append(e.getValue()).append("; ");
        }
        if (asksInv(q)) sb.append("\n").append(invSummary(mc));
        if (asksPts(q)) sb.append("\n").append(ptsSummary(mc));
        sb.append(piglin());
        return sb.toString();
    }

    static String invSummary(MinecraftClient mc) {
        if (mc.player == null) return "";
        Map<String, Integer> m = new TreeMap<>();
        PlayerInventory inv = mc.player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack st = inv.getStack(i);
            if (!st.isEmpty()) m.merge(Registries.ITEM.getId(st.getItem()).getPath(), st.getCount(), Integer::sum);
        }
        if (m.isEmpty()) return "Oyuncunun envanteri boş.";
        StringBuilder sb = new StringBuilder("Oyuncunun envanteri (id x adet): ");
        int n = 0;
        for (Map.Entry<String, Integer> e : m.entrySet()) {
            if (n++ >= 80) break;
            sb.append(e.getKey()).append(" x").append(e.getValue()).append(", ");
        }
        return sb.toString();
    }

    static void ask(String q, boolean keep) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (pending) { chat("§e[AI] Önceki soru hâlâ cevaplanıyor…"); return; }
        pending = true;
        final boolean wiki = useWiki();
        final String sys = systemPrompt(mc, q, wiki);
        final List<String[]> msgs = new ArrayList<>(hist);
        msgs.add(new String[]{"user", q});
        final String prim = cfg.get("saglayici"), back = cfg.get("yedek");
        Thread t = new Thread(() -> {
            String res = null, err = null;
            boolean usedBack = false;
            try {
                res = callW(prim, sys, msgs, wiki);
            } catch (Exception e) {
                err = msg(e);
                if (back != null && !back.isBlank() && !back.equals("yok") && !back.equals(prim)) {
                    try {
                        res = callW(back, sys, msgs, wiki);
                        usedBack = true;
                        err = null;
                    } catch (Exception e2) {
                        err = err + "  |  yedek (" + back + "): " + msg(e2);
                    }
                }
            }
            final String fa = res, fe = err;
            final boolean ub = usedBack;
            mc.execute(() -> { pending = false; deliver(q, fa, fe, ub, keep); });
        }, "oyunai-http");
        t.setDaemon(true);
        t.start();
    }

    static String callW(String prov, String sys, List<String[]> msgs, boolean wiki) throws Exception {
        List<String[]> m = new ArrayList<>(msgs);
        String a = call(prov, sys, m);
        for (int i = 0; wiki && i < 2; i++) {
            Matcher w = ARA.matcher(a);
            if (!w.find()) break;
            String term = w.group(1).trim();
            String res = wiki(term);
            m.add(new String[]{"assistant", a});
            m.add(new String[]{"user", "Minecraft Wiki sonuçları (\"" + term + "\"):\n" + res + "\nBu bilgilere dayanarak cevap ver. Tekrar [[ara:...]] yazma."});
            a = call(prov, sys, m);
        }
        return a;
    }

    static void deliver(String q, String res, String err, boolean ub, boolean keep) {
        if (err != null) { setAns("Hata", err, 1, new ArrayList<>()); return; }
        if (res == null || res.isBlank()) { setAns("Hata", "Boş cevap geldi.", 1, new ArrayList<>()); return; }
        String first = null;
        Matcher tm = TARIF.matcher(res);
        while (tm.find()) if (first == null) first = tm.group(1);
        List<ItemStack> icons = new ArrayList<>();
        Matcher em = ESYA.matcher(res);
        while (em.find() && icons.size() < 8) {
            Item it = findItem(em.group(1));
            if (it == null) continue;
            int cnt = 1;
            try { if (em.group(2) != null) cnt = Math.max(1, Math.min(99, Integer.parseInt(em.group(2)))); } catch (NumberFormatException ignored) { }
            icons.add(new ItemStack(it, cnt));
        }
        String txt = TARIF.matcher(res).replaceAll("");
        txt = ESYA.matcher(txt).replaceAll("");
        txt = ARA.matcher(txt).replaceAll("");
        txt = evalCalc(txt);
        txt = strip(txt);
        if (txt.length() > 2500) txt = txt.substring(0, 2500) + "…";
        if (keep) {
            hist.add(new String[]{"user", q});
            hist.add(new String[]{"assistant", txt});
            while (hist.size() > 16) { hist.remove(0); hist.remove(0); }
        }
        qa.add(new String[]{q, txt});
        while (qa.size() > 30) qa.remove(0);
        setAns("> " + (q.length() > 90 ? q.substring(0, 90) + "…" : q) + (ub ? "   (yedek model)" : ""), txt, 0, icons);
        if (first != null && "true".equals(cfg.get("otomatik_tarif")) && asksRecipe(q)) showRecipe(first, false);
    }

    static String msg(Exception e) {
        if (e instanceof ApiEx) return e.getMessage();
        if (e instanceof IOException) return "Bağlantı hatası, internet yok olabilir (" + e.getClass().getSimpleName() + ")";
        return "Hata: " + e.getClass().getSimpleName() + (e.getMessage() != null ? " " + e.getMessage() : "");
    }

    // ---------------------------------------------------------------- sağlayıcılar

    static String call(String prov, String sys, List<String[]> m) throws Exception {
        boolean net = "true".equals(cfg.get("internet"));
        return switch (prov == null ? "" : prov) {
            case "gemini" -> gemini(sys, m, net);
            case "anthropic" -> anthropic(sys, m, net);
            case "openai" -> openai(sys, m);
            case "ollama" -> ollama(sys, m);
            default -> throw new ApiEx(-1, "Bilinmeyen sağlayıcı: " + prov);
        };
    }

    static String need(String k, String ad) throws ApiEx {
        String v = cfg.get(k);
        if (v == null || v.isBlank()) throw new ApiEx(-1, ad + " anahtarı yok. config/oyunai.txt dosyasındaki " + k + " satırına yaz, sonra /ai yukle");
        return v.trim();
    }

    static JsonObject obj(String k, String v) { JsonObject o = new JsonObject(); o.addProperty(k, v); return o; }

    /** Kota bitince (429) ya da model yoksa (404) listedeki sıradaki modele geçer. */
    static String gemini(String sys, List<String[]> m, boolean net) throws Exception {
        String key = need("anahtar_gemini", "Gemini");
        List<String> models = new ArrayList<>();
        models.add(cfg.get("model_gemini"));
        for (String x : cfg.get("model_listesi").split(",")) {
            x = x.trim();
            if (!x.isEmpty() && !models.contains(x)) models.add(x);
        }
        ApiEx last = null;
        for (String model : models) {
            try {
                String r = geminiOne(key, model, sys, m, net);
                lastModel = "gemini · " + model;
                return r;
            } catch (ApiEx e) {
                last = e;
                if (e.code != 429 && e.code != 404 && e.code != 503) throw e;
            }
        }
        throw last;
    }

    static String geminiOne(String key, String model, String sys, List<String[]> m, boolean net) throws Exception {
        if (searchOff) net = false;
        JsonObject body = new JsonObject();
        JsonObject si = new JsonObject();
        JsonArray sp = new JsonArray();
        sp.add(obj("text", sys));
        si.add("parts", sp);
        body.add("systemInstruction", si);
        JsonArray cs = new JsonArray();
        for (String[] x : m) {
            JsonObject c = new JsonObject();
            c.addProperty("role", x[0].equals("user") ? "user" : "model");
            JsonArray ps = new JsonArray();
            ps.add(obj("text", x[1]));
            c.add("parts", ps);
            cs.add(c);
        }
        body.add("contents", cs);
        if (net) {
            JsonArray tools = new JsonArray();
            JsonObject t = new JsonObject();
            t.add("google_search", new JsonObject());
            tools.add(t);
            body.add("tools", tools);
        }
        String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent";
        String r;
        try {
            r = post(url, Map.of("x-goog-api-key", key), body.toString(), 90);
        } catch (ApiEx e) {
            // ücretsiz katmanda arama aracı kapalıysa 429/400/403 gelebilir: aramasız bir kez daha dene
            if (net && (e.code == 429 || e.code == 400 || e.code == 403)) {
                body.remove("tools");
                r = post(url, Map.of("x-goog-api-key", key), body.toString(), 90);
                searchOff = true;
            } else throw e;
        }
        JsonObject j = JsonParser.parseString(r).getAsJsonObject();
        JsonArray cand = j.has("candidates") ? j.getAsJsonArray("candidates") : null;
        if (cand == null || cand.size() == 0) throw new ApiEx(0, "Boş cevap (içerik engellenmiş olabilir)");
        JsonObject content = cand.get(0).getAsJsonObject().has("content") ? cand.get(0).getAsJsonObject().getAsJsonObject("content") : null;
        if (content == null || !content.has("parts")) throw new ApiEx(0, "Boş cevap geldi");
        StringBuilder sb = new StringBuilder();
        for (JsonElement p : content.getAsJsonArray("parts")) {
            JsonObject po = p.getAsJsonObject();
            if (po.has("text")) sb.append(po.get("text").getAsString());
        }
        return sb.toString().trim();
    }

    static String anthropic(String sys, List<String[]> m, boolean net) throws Exception {
        String key = need("anahtar_anthropic", "Anthropic");
        JsonObject body = new JsonObject();
        body.addProperty("model", cfg.get("model_anthropic"));
        body.addProperty("max_tokens", 1024);
        body.addProperty("system", sys);
        JsonArray ms = new JsonArray();
        for (String[] x : m) {
            JsonObject o = new JsonObject();
            o.addProperty("role", x[0]);
            o.addProperty("content", x[1]);
            ms.add(o);
        }
        body.add("messages", ms);
        if (net) {
            JsonArray tools = new JsonArray();
            JsonObject t = new JsonObject();
            t.addProperty("type", "web_search_20250305");
            t.addProperty("name", "web_search");
            t.addProperty("max_uses", 3);
            tools.add(t);
            body.add("tools", tools);
        }
        Map<String, String> h = new HashMap<>();
        h.put("x-api-key", key);
        h.put("anthropic-version", "2023-06-01");
        String r = post("https://api.anthropic.com/v1/messages", h, body.toString(), 120);
        JsonObject j = JsonParser.parseString(r).getAsJsonObject();
        StringBuilder sb = new StringBuilder();
        if (j.has("content")) for (JsonElement e : j.getAsJsonArray("content")) {
            JsonObject b = e.getAsJsonObject();
            if (b.has("type") && b.get("type").getAsString().equals("text") && b.has("text")) sb.append(b.get("text").getAsString());
        }
        lastModel = "claude · " + cfg.get("model_anthropic");
        return sb.toString().trim();
    }

    static JsonArray chatMsgs(String sys, List<String[]> m) {
        JsonArray ms = new JsonArray();
        JsonObject s = new JsonObject();
        s.addProperty("role", "system");
        s.addProperty("content", sys);
        ms.add(s);
        for (String[] x : m) {
            JsonObject o = new JsonObject();
            o.addProperty("role", x[0]);
            o.addProperty("content", x[1]);
            ms.add(o);
        }
        return ms;
    }

    static String openai(String sys, List<String[]> m) throws Exception {
        String key = cfg.get("anahtar_openai");
        JsonObject body = new JsonObject();
        body.addProperty("model", cfg.get("model_openai"));
        body.add("messages", chatMsgs(sys, m));
        Map<String, String> h = new HashMap<>();
        if (key != null && !key.isBlank()) h.put("Authorization", "Bearer " + key.trim());
        String base = cfg.get("url_openai").replaceAll("/+$", "");
        String r = post(base + "/chat/completions", h, body.toString(), 90);
        JsonObject j = JsonParser.parseString(r).getAsJsonObject();
        JsonArray ch = j.getAsJsonArray("choices");
        if (ch == null || ch.size() == 0) throw new ApiEx(0, "Boş cevap geldi");
        lastModel = "openai · " + cfg.get("model_openai");
        return ch.get(0).getAsJsonObject().getAsJsonObject("message").get("content").getAsString().trim();
    }

    static String ollama(String sys, List<String[]> m) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("model", cfg.get("model_ollama"));
        body.add("messages", chatMsgs(sys, m));
        body.addProperty("stream", false);
        String base = cfg.get("url_ollama").replaceAll("/+$", "");
        try {
            String r = post(base + "/api/chat", new HashMap<>(), body.toString(), 180);
            JsonObject j = JsonParser.parseString(r).getAsJsonObject();
            lastModel = "ollama · " + cfg.get("model_ollama");
            return j.getAsJsonObject("message").get("content").getAsString().trim();
        } catch (java.net.ConnectException e) {
            throw new ApiEx(0, "Ollama çalışmıyor ya da kurulu değil (" + base + ")");
        }
    }

    static String post(String url, Map<String, String> headers, String body, int timeoutSec) throws Exception {
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(10000);
        c.setReadTimeout(timeoutSec * 1000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        try (OutputStream os = c.getOutputStream()) { os.write(body.getBytes(StandardCharsets.UTF_8)); }
        int code = c.getResponseCode();
        InputStream is = code / 100 == 2 ? c.getInputStream() : c.getErrorStream();
        String s = is == null ? "" : new String(is.readAllBytes(), StandardCharsets.UTF_8);
        if (code / 100 != 2) {
            String shortMsg = s;
            try {
                JsonObject j = JsonParser.parseString(s).getAsJsonObject();
                if (j.has("error")) {
                    JsonElement er = j.get("error");
                    if (er.isJsonObject() && er.getAsJsonObject().has("message")) shortMsg = er.getAsJsonObject().get("message").getAsString();
                    else if (er.isJsonPrimitive()) shortMsg = er.getAsString();
                }
            } catch (RuntimeException ignored) {
            }
            if (shortMsg.length() > 180) shortMsg = shortMsg.substring(0, 180) + "…";
            String pre = code == 401 || code == 403 ? "Anahtar reddedildi (" + code + "): "
                    : code == 429 ? "İstek limiti doldu, biraz bekle (429): " : "API hatası " + code + ": ";
            throw new ApiEx(code, pre + shortMsg);
        }
        return s;
    }

    static String get(String url, int timeoutSec) throws IOException {
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(8000);
        c.setReadTimeout(timeoutSec * 1000);
        c.setRequestProperty("User-Agent", "OyunAI-MinecraftMod/1.0 (kisisel kullanim)");
        int code = c.getResponseCode();
        InputStream is = code / 100 == 2 ? c.getInputStream() : c.getErrorStream();
        String s = is == null ? "" : new String(is.readAllBytes(), StandardCharsets.UTF_8);
        if (code / 100 != 2) throw new IOException("HTTP " + code);
        return s;
    }

    /** Minecraft Wiki'de arar, en iyi 2 sayfanın girişini döndürür. */
    static String wiki(String term) {
        try {
            String q = URLEncoder.encode(term, StandardCharsets.UTF_8);
            String r = get("https://minecraft.wiki/api.php?action=query&list=search&srlimit=3&format=json&srsearch=" + q, 15);
            JsonArray sr = JsonParser.parseString(r).getAsJsonObject().getAsJsonObject("query").getAsJsonArray("search");
            StringBuilder sb = new StringBuilder();
            int n = 0;
            for (JsonElement e : sr) {
                if (n >= 2) break;
                JsonObject o = e.getAsJsonObject();
                String title = o.get("title").getAsString();
                String extract = "";
                try {
                    String r2 = get("https://minecraft.wiki/api.php?action=query&prop=extracts&exintro=1&explaintext=1&exchars=1500&redirects=1&format=json&titles="
                            + URLEncoder.encode(title, StandardCharsets.UTF_8), 15);
                    JsonObject pages = JsonParser.parseString(r2).getAsJsonObject().getAsJsonObject("query").getAsJsonObject("pages");
                    for (Map.Entry<String, JsonElement> en : pages.entrySet()) {
                        JsonObject pg = en.getValue().getAsJsonObject();
                        if (pg.has("extract")) extract = pg.get("extract").getAsString();
                    }
                } catch (Exception ignored) {
                }
                if (extract.isBlank() && o.has("snippet")) extract = o.get("snippet").getAsString().replaceAll("<[^>]+>", "");
                sb.append("## ").append(title).append("\n").append(extract.trim()).append("\n\n");
                n++;
            }
            if (sb.length() == 0) return "Sonuç bulunamadı.";
            return sb.length() > 3500 ? sb.substring(0, 3500) : sb.toString();
        } catch (Exception e) {
            return "Wiki'ye ulaşılamadı.";
        }
    }

    // ---------------------------------------------------------------- piglin takas verisi

    static String piglin() {
        if (piglinCache != null) return piglinCache;
        piglinCache = "";
        try {
            Optional<ModContainer> mc = FabricLoader.getInstance().getModContainer("minecraft");
            if (mc.isEmpty()) return piglinCache;
            Optional<Path> p = mc.get().findPath("data/minecraft/loot_table/gameplay/piglin_bartering.json");
            if (p.isEmpty()) return piglinCache;
            JsonObject j = JsonParser.parseString(Files.readString(p.get())).getAsJsonObject();
            StringBuilder sb = new StringBuilder("\nPiglin takas havuzu (oyun verisi; oyuncu altın külçe verir; parantez içi ağırlık): ");
            for (JsonElement pe : j.getAsJsonArray("pools")) {
                for (JsonElement ee : pe.getAsJsonObject().getAsJsonArray("entries")) {
                    JsonObject e = ee.getAsJsonObject();
                    String name = e.has("name") ? e.get("name").getAsString().replace("minecraft:", "") : "?";
                    int w = e.has("weight") ? e.get("weight").getAsInt() : 1;
                    String cnt = "";
                    if (e.has("functions")) for (JsonElement fe : e.getAsJsonArray("functions")) {
                        JsonObject f = fe.getAsJsonObject();
                        if (f.has("count")) {
                            JsonElement ce = f.get("count");
                            if (ce.isJsonPrimitive()) cnt = " x" + ce.getAsString();
                            else if (ce.getAsJsonObject().has("min")) cnt = " x" + ce.getAsJsonObject().get("min") + "-" + ce.getAsJsonObject().get("max");
                        }
                    }
                    sb.append(name).append(cnt).append(" (").append(w).append("), ");
                }
            }
            piglinCache = sb.toString();
        } catch (Exception ignored) {
        }
        return piglinCache;
    }

    // ---------------------------------------------------------------- hesap makinesi

    static class Calc {
        final String s;
        int p = 0;
        Calc(String in) { s = in.toLowerCase(Locale.ROOT).replace(" ", "").replace("×", "*").replace("÷", "/"); }

        double run() {
            double v = expr();
            if (p != s.length()) throw new ArithmeticException("beklenmeyen: " + s.substring(p));
            return v;
        }

        double expr() {
            double v = term();
            while (p < s.length()) {
                char c = s.charAt(p);
                if (c == '+') { p++; v += term(); }
                else if (c == '-') { p++; v -= term(); }
                else break;
            }
            return v;
        }

        double term() {
            double v = pow();
            while (p < s.length()) {
                char c = s.charAt(p);
                if (c == '*') { p++; v *= pow(); }
                else if (c == '/') { p++; double d = pow(); if (d == 0) throw new ArithmeticException("sıfıra bölme"); v /= d; }
                else if (c == '%') { p++; double d = pow(); if (d == 0) throw new ArithmeticException("sıfıra bölme"); v %= d; }
                else break;
            }
            return v;
        }

        double pow() {
            double b = unary();
            if (p < s.length() && s.charAt(p) == '^') { p++; return Math.pow(b, pow()); }
            return b;
        }

        double unary() {
            if (p < s.length() && s.charAt(p) == '-') { p++; return -unary(); }
            if (p < s.length() && s.charAt(p) == '+') { p++; return unary(); }
            return prim();
        }

        double prim() {
            if (p >= s.length()) throw new ArithmeticException("eksik ifade");
            char c = s.charAt(p);
            if (c == '(') {
                p++;
                double v = expr();
                if (p >= s.length() || s.charAt(p) != ')') throw new ArithmeticException("parantez");
                p++;
                return v;
            }
            if (Character.isDigit(c) || c == '.') {
                int st = p;
                while (p < s.length() && (Character.isDigit(s.charAt(p)) || s.charAt(p) == '.')) p++;
                return Double.parseDouble(s.substring(st, p));
            }
            if (Character.isLetter(c)) {
                int st = p;
                while (p < s.length() && Character.isLetter(s.charAt(p))) p++;
                String id = s.substring(st, p);
                if (p < s.length() && s.charAt(p) == '(') {
                    p++;
                    List<Double> a = new ArrayList<>();
                    if (p < s.length() && s.charAt(p) == ')') p++;
                    else {
                        while (true) {
                            a.add(expr());
                            if (p < s.length() && s.charAt(p) == ',') { p++; continue; }
                            if (p < s.length() && s.charAt(p) == ')') { p++; break; }
                            throw new ArithmeticException("parantez");
                        }
                    }
                    return fn(id, a);
                }
                return switch (id) {
                    case "stack" -> 64;
                    case "sandik" -> 1728;
                    case "dsandik" -> 3456;
                    case "shulker" -> 1728;
                    case "pi" -> Math.PI;
                    default -> throw new ArithmeticException("bilinmeyen: " + id);
                };
            }
            throw new ArithmeticException("beklenmeyen: " + c);
        }

        double fn(String id, List<Double> a) {
            if (a.isEmpty()) throw new ArithmeticException("argüman yok");
            return switch (id) {
                case "ceil" -> Math.ceil(a.get(0));
                case "floor" -> Math.floor(a.get(0));
                case "round" -> Math.round(a.get(0));
                case "sqrt" -> Math.sqrt(a.get(0));
                case "abs" -> Math.abs(a.get(0));
                case "min" -> { double m = a.get(0); for (double x : a) m = Math.min(m, x); yield m; }
                case "max" -> { double m = a.get(0); for (double x : a) m = Math.max(m, x); yield m; }
                default -> throw new ArithmeticException("bilinmeyen fonksiyon: " + id);
            };
        }
    }

    static String fmt(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "?";
        if (Math.abs(v - Math.rint(v)) < 1e-9 && Math.abs(v) < 1e15) return String.valueOf((long) Math.rint(v));
        String t = String.format(Locale.ROOT, "%.2f", v);
        if (t.contains(".")) t = t.replaceAll("0+$", "").replaceAll("\\.$", "");
        return t.replace('.', ',');
    }

    static String evalCalc(String text) {
        Matcher m = HESAP.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String r;
            try { r = fmt(new Calc(m.group(1)).run()); } catch (RuntimeException e) { r = "?"; }
            m.appendReplacement(sb, Matcher.quoteReplacement(r));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    static void hesap(String expr) {
        try {
            double v = new Calc(expr).run();
            StringBuilder sb = new StringBuilder("Sonuç: " + fmt(v));
            if (Math.abs(v - Math.rint(v)) < 1e-9 && v >= 64) {
                long n = (long) Math.rint(v);
                sb.append("\n").append(n / 64).append(" stack");
                if (n % 64 != 0) sb.append(" + ").append(n % 64);
                sb.append(" · ").append((n + 1727) / 1728).append(" sandık/shulker (27 slot)");
            }
            setAns("= " + expr, sb.toString(), 0, new ArrayList<>());
        } catch (RuntimeException e) {
            setAns("Hesap hatası", "İfadeyi anlayamadım: " + e.getMessage(), 1, new ArrayList<>());
        }
    }

    // ---------------------------------------------------------------- cevap paneli

    static MutableText colorLine(String line, int kind) {
        if (kind == 1) return Text.literal(line).formatted(Formatting.RED);
        MutableText out = Text.empty();
        boolean res = RESLINE.matcher(line).find();
        Formatting base = res ? Formatting.GOLD : Formatting.WHITE;
        Matcher m = NUM.matcher(line);
        int last = 0;
        while (m.find()) {
            if (m.start() > last) out.append(Text.literal(line.substring(last, m.start())).formatted(base));
            out.append(Text.literal(m.group()).formatted(Formatting.GREEN, Formatting.BOLD));
            last = m.end();
        }
        if (last < line.length()) out.append(Text.literal(line.substring(last)).formatted(base));
        return out;
    }

    /** kind: 0 normal, 1 hata. Panel kapalıysa sohbete yazar. */
    static void setAns(String header, String body, int kind, List<ItemStack> icons) {
        MinecraftClient mc = MinecraftClient.getInstance();
        String clean = evalCalc(body);
        if (!"true".equals(cfg.get("panel"))) {
            if (header != null) chat("§7" + header);
            for (String l : clean.split("\n")) if (!l.isBlank()) chat((kind == 1 ? "§c" : "§b[AI] §f") + l.trim());
            return;
        }
        Ans a = new Ans();
        if (header != null) a.paras.add(Text.literal(header).formatted(Formatting.GRAY, Formatting.ITALIC));
        for (String l : clean.split("\n")) if (!l.isBlank()) a.paras.add(colorLine(l.trim(), kind));
        a.icons = icons;
        ans = a;
        if (kind == 0 && "true".equals(cfg.get("ses")) && mc.getSoundManager() != null) {
            try { mc.getSoundManager().play(PositionedSoundInstance.master(SoundEvents.BLOCK_NOTE_BLOCK_PLING.value(), 1.4f)); } catch (RuntimeException ignored) { }
        }
    }

    static void scroll(int d) {
        Ans a = ans;
        if (a != null) a.scroll = Math.max(0, a.scroll + d);
    }

    static int[] place(String konum, int ox, int oy, int w, int h, int sw, int sh) {
        boolean right = konum.startsWith("sag"), bottom = konum.endsWith("alt");
        return new int[]{right ? sw - w - ox : ox, bottom ? sh - h - oy : oy};
    }

    static void render(DrawContext ctx) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null) return;
        renderAnswer(ctx, mc);
        renderPanel(ctx, mc);
    }

    static void renderAnswer(DrawContext ctx, MinecraftClient mc) {
        if (!"true".equals(cfg.get("panel"))) return;
        Ans a = ans;
        boolean th = pending;
        if (a == null && !th) return;
        int sure = ci("panel_sure", 90);
        if (a != null && !th && sure > 0 && System.currentTimeMillis() - a.start > sure * 1000L) { ans = null; return; }
        int sw = mc.getWindow().getScaledWidth(), sh = mc.getWindow().getScaledHeight();
        int W = ci("panel_gen", 190), Hmax = ci("panel_yuk", 220);
        float sc = Math.max(0.6f, ci("panel_yazi", 115) / 100f);
        TextRenderer tr = mc.textRenderer;
        int wrapW = Math.max(20, (int) ((W - 12) / sc));
        List<OrderedText> lines;
        if (th) {
            lines = tr.wrapLines(Text.literal("AI düşünüyor…").formatted(Formatting.AQUA), wrapW);
        } else {
            if (a.cache == null || a.cacheW != wrapW) {
                a.cache = new ArrayList<>();
                for (Text t : a.paras) a.cache.addAll(tr.wrapLines(t, wrapW));
                a.cacheW = wrapW;
            }
            lines = a.cache;
        }
        int lh = 10, footerH = 12;
        int iconRow = (!th && a != null && !a.icons.isEmpty()) ? 22 : 0;
        int maxLines = Math.max(1, (int) ((Hmax - 12 - footerH - iconRow) / (lh * sc)));
        int total = lines.size();
        int scroll = (th || a == null) ? 0 : Math.max(0, Math.min(a.scroll, Math.max(0, total - maxLines)));
        if (!th && a != null) a.scroll = scroll;
        int shown = Math.min(maxLines, total - scroll);
        int H = (int) (shown * lh * sc) + 12 + footerH + iconRow;
        int[] pos = place(cfg.get("panel_konum"), ci("panel_x", 6), ci("panel_y", 30), W, H, sw, sh);
        int x = pos[0], y = pos[1];
        ctx.fill(x, y, x + W, y + H, 0xE0101018);
        ctx.fill(x, y, x + W, y + 1, 0xFF55AAFF);
        ctx.fill(x, y + H - 1, x + W, y + H, 0xFF55AAFF);
        ctx.fill(x, y, x + 1, y + H, 0xFF55AAFF);
        ctx.fill(x + W - 1, y, x + W, y + H, 0xFF55AAFF);
        var mx = ctx.getMatrices();
        mx.pushMatrix();
        mx.translate(x + 6, y + 6);
        mx.scale(sc, sc);
        for (int i = 0; i < shown; i++) ctx.drawTextWithShadow(tr, lines.get(scroll + i), 0, i * lh, 0xFFFFFFFF);
        mx.popMatrix();
        int bodyBottom = y + 6 + (int) (shown * lh * sc);
        if (iconRow > 0) {
            int ix = x + 6;
            for (ItemStack st : a.icons) {
                if (ix + 18 > x + W - 4) break;
                ctx.drawItem(st, ix, bodyBottom + 3);
                ctx.drawStackOverlay(tr, st, ix, bodyBottom + 3);
                ix += 20;
            }
        }
        String foot = th ? "" : (lastModel.isEmpty() ? "" : lastModel) + (total > maxLines ? "  ·  " + (scroll + 1) + "-" + (scroll + shown) + "/" + total + "  PgUp/PgDn" : "");
        if (!foot.isEmpty()) ctx.drawTextWithShadow(tr, Text.literal(foot), x + 6, y + H - 11, 0xFF8899AA);
    }

    // ---------------------------------------------------------------- tarif paneli

    static void renderPanel(DrawContext ctx, MinecraftClient mc) {
        Panel p = panel;
        if (p == null) return;
        long now = System.currentTimeMillis();
        if (now - p.start > 25000) { panel = null; return; }
        int ri = (int) ((now - p.start) / 3500) % p.list.size();
        Rcp r = p.list.get(ri);
        int W = 140, H = 104;
        int[] pos = place(cfg.get("tarif_konum"), ci("tarif_x", 6), ci("tarif_y", 6), W, H, mc.getWindow().getScaledWidth(), mc.getWindow().getScaledHeight());
        int x = pos[0], y = pos[1];
        ctx.fill(x, y, x + W, y + H, 0xDD101018);
        ctx.fill(x, y, x + W, y + 1, 0xFF5577FF);
        ctx.fill(x, y + H - 1, x + W, y + H, 0xFF5577FF);
        ctx.fill(x, y, x + 1, y + H, 0xFF5577FF);
        ctx.fill(x + W - 1, y, x + W, y + H, 0xFF5577FF);
        ItemStack rs = new ItemStack(r.result, r.count);
        ctx.drawTextWithShadow(mc.textRenderer, rs.getName(), x + 8, y + 7, 0xFFFFFFFF);
        int gx = x + 10, gy = y + 24;
        for (int i = 0; i < 9; i++) {
            int cx = gx + (i % 3) * 19, cy = gy + (i / 3) * 19;
            List<Item> c = r.cells[i];
            if (r.kind == 0 || c != null) {
                ctx.fill(cx - 1, cy - 1, cx + 17, cy + 17, 0xFF373737);
                ctx.fill(cx, cy, cx + 16, cy + 16, 0xFF8B8B8B);
            }
            if (c != null && !c.isEmpty()) {
                Item item = c.get((int) ((now - p.start) / 900) % c.size());
                ctx.drawItem(new ItemStack(item), cx, cy);
            }
        }
        ctx.drawTextWithShadow(mc.textRenderer, Text.literal("→"), gx + 62, gy + 22, 0xFFFFFF55);
        int rx = gx + 82, ry = gy + 19;
        ctx.fill(rx - 1, ry - 1, rx + 17, ry + 17, 0xFF373737);
        ctx.fill(rx, ry, rx + 16, ry + 16, 0xFF8B8B8B);
        ctx.drawItem(rs, rx, ry);
        ctx.drawStackOverlay(mc.textRenderer, rs, rx, ry);
        String foot = r.label + (p.list.size() > 1 ? "   " + (ri + 1) + "/" + p.list.size() : "");
        ctx.drawTextWithShadow(mc.textRenderer, Text.literal(foot), x + 8, y + H - 14, 0xFFAAAAAA);
    }

    // ---------------------------------------------------------------- eksik malzeme

    static void eksik(String arg) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null) return;
        Matcher m = Pattern.compile("^(.*?)(?:\\s+(\\d+))?$").matcher(arg.trim());
        String name = arg.trim();
        int adet = 1;
        if (m.find()) {
            name = m.group(1).trim();
            if (m.group(2) != null) adet = Math.max(1, Math.min(2304, Integer.parseInt(m.group(2))));
        }
        Item target = findItem(name);
        if (target == null) { setAns("Eksik", "Eşya bulunamadı: " + name, 1, new ArrayList<>()); return; }
        String id = Registries.ITEM.getId(target).toString();
        Rcp rc = null;
        JsonObject rj = null;
        for (JsonObject j : recipesFor(id)) {
            Rcp r = parse(j);
            if (r != null && r.kind == 0) { rc = r; rj = j; break; }
        }
        if (rc == null) { setAns("Eksik", "Bu eşyanın çalışma masası tarifi yok.", 1, new ArrayList<>()); return; }
        Map<Item, Integer> have = new HashMap<>();
        PlayerInventory inv = mc.player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack st = inv.getStack(i);
            if (!st.isEmpty()) have.merge(st.getItem(), st.getCount(), Integer::sum);
        }
        List<JsonElement> parts = new ArrayList<>();
        String type = rj.get("type").getAsString().replace("minecraft:", "");
        if (type.equals("crafting_shaped")) {
            JsonObject key = rj.getAsJsonObject("key");
            for (JsonElement row : rj.getAsJsonArray("pattern"))
                for (char ch : row.getAsString().toCharArray())
                    if (ch != ' ' && key.has(String.valueOf(ch))) parts.add(key.get(String.valueOf(ch)));
        } else if (type.equals("crafting_shapeless")) {
            for (JsonElement e : rj.getAsJsonArray("ingredients")) parts.add(e);
        } else {
            setAns("Eksik", "Bu tarif türü için hesap yapamıyorum.", 1, new ArrayList<>());
            return;
        }
        int crafts = (adet + rc.count - 1) / rc.count;
        Map<Item, Integer> need = new LinkedHashMap<>();
        for (JsonElement e : parts) {
            List<Item> opts = ing(e);
            if (opts.isEmpty()) continue;
            Item pick = opts.get(0);
            for (Item o : opts) if (have.getOrDefault(o, 0) > 0) { pick = o; break; }
            need.merge(pick, crafts, Integer::sum);
        }
        StringBuilder sb = new StringBuilder("Hedef: " + adet + " x " + new ItemStack(target).getName().getString()
                + " (" + crafts + " craft)\n");
        List<ItemStack> icons = new ArrayList<>();
        boolean any = false;
        for (Map.Entry<Item, Integer> e : need.entrySet()) {
            int h = have.getOrDefault(e.getKey(), 0), n = e.getValue();
            String nm = new ItemStack(e.getKey()).getName().getString();
            if (h >= n) sb.append("• ").append(nm).append(": ").append(n).append(" gerekli, yeter\n");
            else {
                sb.append("Eksik: ").append(nm).append(": ").append(n).append(" gerekli, ").append(h).append(" var, ").append(n - h).append(" eksik\n");
                if (icons.size() < 8) icons.add(new ItemStack(e.getKey(), Math.min(99, n - h)));
                any = true;
            }
        }
        sb.append(any ? "Ara ürünler açılmadı, sadece doğrudan malzemeler hesaplandı." : "Hepsi envanterinde var.");
        setAns("Eksik malzeme", sb.toString(), 0, icons);
    }

    // ---------------------------------------------------------------- geçmiş, hatırlatıcı, nokta defteri

    static void gecmis(int n) {
        if (qa.isEmpty()) { setAns("Geçmiş", "Henüz soru sormadın.", 0, new ArrayList<>()); return; }
        StringBuilder sb = new StringBuilder();
        int from = Math.max(0, qa.size() - n);
        for (int i = from; i < qa.size(); i++) {
            String a = qa.get(i)[1];
            if (a.length() > 220) a = a.substring(0, 220) + "…";
            sb.append("• Soru: ").append(qa.get(i)[0]).append("\n").append(a.replace("\n", " ")).append("\n");
        }
        setAns("Son " + (qa.size() - from) + " soru", sb.toString(), 0, new ArrayList<>());
    }

    static void checkReminders() {
        if (rems.isEmpty()) return;
        long now = System.currentTimeMillis();
        Iterator<Rem> it = rems.iterator();
        while (it.hasNext()) {
            Rem r = it.next();
            if (r.due <= now) {
                it.remove();
                setAns("⏰ Hatırlatma", "Sonuç: " + r.text, 0, new ArrayList<>());
            }
        }
    }

    static Path ptsFile() { return dir().resolve("noktalar.txt"); }

    static List<String[]> readPts() {
        List<String[]> l = new ArrayList<>();
        try {
            if (Files.exists(ptsFile()))
                for (String s : Files.readAllLines(ptsFile(), StandardCharsets.UTF_8)) {
                    String[] p = s.split("\\|");
                    if (p.length == 5) l.add(p);
                }
        } catch (IOException ignored) {
        }
        return l;
    }

    static void writePts(List<String[]> l) {
        try {
            Files.createDirectories(dir());
            List<String> out = new ArrayList<>();
            for (String[] p : l) out.add(String.join("|", p));
            Files.write(ptsFile(), out, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
    }

    static String ptsSummary(MinecraftClient mc) {
        List<String[]> l = readPts();
        StringBuilder sb = new StringBuilder();
        if (mc.player != null && mc.world != null)
            sb.append("Oyuncunun şu anki konumu: boyut=").append(mc.world.getRegistryKey().getValue().getPath())
                    .append(" x=").append((int) mc.player.getX()).append(" y=").append((int) mc.player.getY())
                    .append(" z=").append((int) mc.player.getZ()).append(". ");
        if (l.isEmpty()) return sb.append("Kayıtlı nokta yok.").toString();
        sb.append("Oyuncunun kayıtlı noktaları (ad boyut x y z): ");
        int n = 0;
        for (String[] p : l) { if (n++ >= 20) break; sb.append(String.join(" ", p)).append("; "); }
        return sb.toString();
    }

    static String dirName(double dx, double dz) {
        double ang = Math.toDegrees(Math.atan2(dx, -dz));
        if (ang < 0) ang += 360;
        String[] n = {"kuzey", "kuzeydoğu", "doğu", "güneydoğu", "güney", "güneybatı", "batı", "kuzeybatı"};
        return n[(int) Math.round(ang / 45.0) % 8];
    }

    static void nokta(String op, String ad) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null || mc.world == null) return;
        String ad2 = clean(ad).toLowerCase(Locale.ROOT);
        List<String[]> l = readPts();
        String dim = mc.world.getRegistryKey().getValue().getPath();
        switch (op) {
            case "ekle" -> {
                if (ad2.isEmpty()) return;
                l.removeIf(p -> p[0].equals(ad2));
                l.add(new String[]{ad2, dim, String.valueOf((int) Math.floor(mc.player.getX())),
                        String.valueOf((int) Math.floor(mc.player.getY())), String.valueOf((int) Math.floor(mc.player.getZ()))});
                writePts(l);
                chat("§7[AI] Nokta kaydedildi: " + ad2 + " (" + dim + " " + (int) mc.player.getX() + " " + (int) mc.player.getY() + " " + (int) mc.player.getZ() + ")");
            }
            case "sil" -> {
                boolean r = l.removeIf(p -> p[0].equals(ad2));
                writePts(l);
                chat("§7[AI] " + (r ? "Silindi: " : "Böyle bir nokta yok: ") + ad2);
            }
            case "liste" -> {
                if (l.isEmpty()) { setAns("Noktalar", "Kayıtlı nokta yok. /ai nokta ekle <ad>", 0, new ArrayList<>()); return; }
                StringBuilder sb = new StringBuilder();
                for (String[] p : l) sb.append("• ").append(p[0]).append(": ").append(p[1]).append(" ").append(p[2]).append(" ").append(p[3]).append(" ").append(p[4]).append("\n");
                setAns("Noktalar", sb.toString(), 0, new ArrayList<>());
            }
            case "git" -> {
                for (String[] p : l) {
                    if (!p[0].equals(ad2)) continue;
                    double dx = Double.parseDouble(p[2]) + 0.5 - mc.player.getX();
                    double dy = Double.parseDouble(p[3]) - mc.player.getY();
                    double dz = Double.parseDouble(p[4]) + 0.5 - mc.player.getZ();
                    StringBuilder sb = new StringBuilder();
                    if (!p[1].equals(dim)) {
                        sb.append("Bu nokta başka boyutta (").append(p[1]).append("). Nether'de koordinatlar 8'e bölünür.\n");
                    }
                    sb.append("Yön: ").append(dirName(dx, dz)).append("\n");
                    sb.append("Sonuç: ").append(fmt(Math.hypot(dx, dz))).append(" blok uzakta, yükseklik farkı ").append(fmt(dy)).append("\n");
                    sb.append("Hedef: ").append(p[2]).append(" ").append(p[3]).append(" ").append(p[4]);
                    setAns("Nokta: " + ad2, sb.toString(), 0, new ArrayList<>());
                    return;
                }
                chat("§c[AI] Böyle bir nokta yok: " + ad2);
            }
            default -> { }
        }
    }

    // ---------------------------------------------------------------- tarifler

    static synchronized String loadIndex() {
        if (idx != null) return null;
        Map<String, List<JsonObject>> m = new HashMap<>();
        int n = 0;
        try {
            Optional<ModContainer> mc = FabricLoader.getInstance().getModContainer("minecraft");
            Optional<Path> dir = mc.isPresent() ? mc.get().findPath("data/minecraft/recipe") : Optional.empty();
            if (dir.isPresent()) {
                try (Stream<Path> s = Files.walk(dir.get())) {
                    for (Path p : (Iterable<Path>) s::iterator) {
                        if (!p.toString().endsWith(".json")) continue;
                        try {
                            JsonObject j = JsonParser.parseString(Files.readString(p)).getAsJsonObject();
                            String rid = resultId(j);
                            if (rid == null) continue;
                            m.computeIfAbsent(rid, k -> new ArrayList<>()).add(j);
                            n++;
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        idx = m;
        return n == 0 ? "Tarif verisi oyun dosyasında bulunamadı" : null;
    }

    static String resultId(JsonObject j) {
        if (!j.has("result")) return null;
        JsonElement re = j.get("result");
        if (re.isJsonPrimitive()) return re.getAsString();
        JsonObject ro = re.getAsJsonObject();
        if (ro.has("id")) return ro.get("id").getAsString();
        if (ro.has("item")) return ro.get("item").getAsString();
        return null;
    }

    static List<JsonObject> recipesFor(String id) {
        loadIndex();
        List<JsonObject> l = idx.get(id);
        if (l != null && !l.isEmpty()) return l;
        // yedek: tarif dosyası eşya adıyla aynıysa doğrudan oku
        List<JsonObject> out = new ArrayList<>();
        try {
            String name = id.contains(":") ? id.substring(id.indexOf(':') + 1) : id;
            Optional<ModContainer> mc = FabricLoader.getInstance().getModContainer("minecraft");
            if (mc.isPresent()) {
                Optional<Path> p = mc.get().findPath("data/minecraft/recipe/" + name + ".json");
                if (p.isPresent()) out.add(JsonParser.parseString(Files.readString(p.get())).getAsJsonObject());
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static List<Item> ing(JsonElement e) {
        List<Item> out = new ArrayList<>();
        if (e == null || e.isJsonNull()) return out;
        if (e.isJsonArray()) { for (JsonElement x : e.getAsJsonArray()) out.addAll(ing(x)); return out; }
        String s = null;
        if (e.isJsonPrimitive()) s = e.getAsString();
        else if (e.isJsonObject()) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("item")) s = o.get("item").getAsString();
            else if (o.has("tag")) s = "#" + o.get("tag").getAsString();
        }
        if (s == null) return out;
        if (s.startsWith("#")) {
            Identifier id = Identifier.tryParse(s.substring(1));
            if (id != null) {
                for (var en : Registries.ITEM.iterateEntries(TagKey.of(RegistryKeys.ITEM, id))) out.add(en.value());
            }
        } else {
            Identifier id = Identifier.tryParse(s);
            if (id != null && Registries.ITEM.containsId(id)) out.add(Registries.ITEM.get(id));
        }
        return out;
    }

    static void put(Rcp r, int cell, JsonElement e) {
        List<Item> l = ing(e);
        if (l.isEmpty()) l.add(Items.BARRIER);
        r.cells[cell] = l;
    }

    static Rcp parse(JsonObject j) {
        try {
            String type = j.get("type").getAsString().replace("minecraft:", "");
            String rid = resultId(j);
            if (rid == null) return null;
            Identifier rId = Identifier.tryParse(rid);
            if (rId == null || !Registries.ITEM.containsId(rId)) return null;
            Rcp r = new Rcp();
            r.result = Registries.ITEM.get(rId);
            if (j.get("result").isJsonObject() && j.getAsJsonObject("result").has("count")) r.count = j.getAsJsonObject("result").get("count").getAsInt();
            switch (type) {
                case "crafting_shaped" -> {
                    r.label = "Çalışma masası (şekilli)";
                    JsonObject key = j.getAsJsonObject("key");
                    JsonArray pat = j.getAsJsonArray("pattern");
                    for (int row = 0; row < pat.size() && row < 3; row++) {
                        String line = pat.get(row).getAsString();
                        for (int col = 0; col < line.length() && col < 3; col++) {
                            String ch = String.valueOf(line.charAt(col));
                            if (ch.equals(" ") || !key.has(ch)) continue;
                            put(r, row * 3 + col, key.get(ch));
                        }
                    }
                }
                case "crafting_shapeless" -> {
                    r.label = "Çalışma masası (şekilsiz)";
                    JsonArray a = j.getAsJsonArray("ingredients");
                    for (int i = 0; i < a.size() && i < 9; i++) put(r, i, a.get(i));
                }
                case "crafting_transmute" -> {
                    r.label = "Çalışma masası";
                    put(r, 0, j.get("input"));
                    put(r, 1, j.get("material"));
                }
                case "smelting", "blasting", "smoking", "campfire_cooking" -> {
                    r.kind = 1;
                    r.label = switch (type) {
                        case "smelting" -> "Fırın";
                        case "blasting" -> "Yüksek fırın";
                        case "smoking" -> "Dumanlı fırın";
                        default -> "Kamp ateşi";
                    };
                    put(r, 4, j.get("ingredient"));
                }
                case "stonecutting" -> {
                    r.kind = 1;
                    r.label = "Taş kesici";
                    put(r, 4, j.get("ingredient"));
                }
                case "smithing_transform" -> {
                    r.kind = 2;
                    r.label = "Demirci masası";
                    put(r, 3, j.get("template"));
                    put(r, 4, j.get("base"));
                    put(r, 5, j.get("addition"));
                }
                default -> { return null; }
            }
            return r;
        } catch (Exception e) {
            return null;
        }
    }

    static Item findItem(String q) {
        q = q.trim();
        if (q.isEmpty()) return null;
        String idq = q.toLowerCase(Locale.ROOT).replace(' ', '_');
        Identifier id = Identifier.tryParse(idq.contains(":") ? idq : "minecraft:" + idq);
        if (id != null && Registries.ITEM.containsId(id)) {
            Item it = Registries.ITEM.get(id);
            if (it != Items.AIR) return it;
        }
        Locale tr = Locale.forLanguageTag("tr");
        String lq = q.toLowerCase(tr);
        Item contains = null;
        for (Item it : Registries.ITEM) {
            if (it == Items.AIR) continue;
            String n = new ItemStack(it).getName().getString().toLowerCase(tr);
            if (n.equals(lq)) return it;
            if (contains == null && n.contains(lq)) contains = it;
        }
        return contains;
    }

    static void showRecipe(String q, boolean verbose) {
        Item it = findItem(q);
        if (it == null) { if (verbose) chat("§c[AI] Eşya bulunamadı: " + q); return; }
        String id = Registries.ITEM.getId(it).toString();
        List<JsonObject> raw = recipesFor(id);
        Panel p = new Panel();
        for (JsonObject j : raw) {
            Rcp r = parse(j);
            if (r != null) p.list.add(r);
            if (p.list.size() >= 6) break;
        }
        if (p.list.isEmpty()) {
            if (verbose) {
                String err = idx == null || idx.isEmpty() ? loadIndex() : null;
                chat("§e[AI] " + (err != null ? err : "Bu eşyanın craft, fırın ya da taş kesici tarifi yok (doğada bulunur ya da başka yolla elde edilir)."));
            }
            return;
        }
        panel = p;
    }

    // ---------------------------------------------------------------- sohbet kaydı

    static boolean wordCh(char c) { return Character.isLetterOrDigit(c) || c == '_'; }

    static void maybeLog(String s) {
        if (tracked.isEmpty() || s == null) return;
        String low = s.toLowerCase(Locale.ROOT);
        int sep = -1;
        for (int i = 0; i < low.length(); i++) {
            char c = low.charAt(i);
            if (c == ':' || c == '»' || c == '>' || c == '›' || c == '→') { sep = i; break; }
        }
        if (sep < 0) return;
        for (String n : tracked) {
            int i = low.indexOf(n);
            if (i < 0 || i + n.length() > sep || sep - (i + n.length()) > 16) continue;
            if (i > 0 && wordCh(low.charAt(i - 1))) continue;
            if (i + n.length() < low.length() && wordCh(low.charAt(i + n.length()))) continue;
            try {
                Path d = dir().resolve("kayit");
                Files.createDirectories(d);
                String line = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + " | " + s + "\n";
                Files.writeString(d.resolve(n + ".txt"), line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ignored) {
            }
            return;
        }
    }

    static List<String> lastLines(String player, int n) throws IOException {
        Path f = dir().resolve("kayit").resolve(clean(player).toLowerCase(Locale.ROOT) + ".txt");
        if (!Files.exists(f)) return List.of();
        List<String> all = Files.readAllLines(f, StandardCharsets.UTF_8);
        return all.subList(Math.max(0, all.size() - n), all.size());
    }

    static void oku(String player, int n) {
        try {
            List<String> l = lastLines(player, n);
            if (l.isEmpty()) { chat("§e[AI] " + player + " için kayıt yok."); return; }
            for (String s : l) chat("§7" + s);
        } catch (IOException e) {
            chat("§c[AI] Kayıt okunamadı.");
        }
    }

    static void ozet(String player) {
        try {
            List<String> l = lastLines(player, 150);
            if (l.isEmpty()) { chat("§e[AI] " + player + " için kayıt yok."); return; }
            ask(player + " adlı oyuncunun son sohbet kaydı aşağıda. Kısaca özetle: ne konuşmuş, kimlerle, dikkat çeken bir şey var mı?\n\n"
                    + String.join("\n", l), false);
        } catch (IOException e) {
            chat("§c[AI] Kayıt okunamadı.");
        }
    }

}
