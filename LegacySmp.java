package smp.legacy;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.serialization.JsonOps;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.Filterable;
import net.minecraft.util.Prediction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.component.WrittenBookContent;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

public class LegacySmp implements ModInitializer {
    // Settings you may want to change
    private static final int RUIN_AFTER_DAYS = 14;
    private static final int RUIN_RADIUS = 12;

    static class Quest { int id; String owner, ownerName; JsonElement reward, wanted; }
    static class Parcel { int id; String from, fromName, to, toName, courier; JsonElement item, pay; }
    static class Claim { String dimension; int x, y, z; long lastSeen; }
    static class Data {
        int nextId = 1;
        List<Quest> quests = new ArrayList<>();
        List<Parcel> parcels = new ArrayList<>();
        List<String> history = new ArrayList<>();
        Map<String, Claim> claims = new HashMap<>();
        Map<String, List<JsonElement>> waiting = new HashMap<>();
    }

    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private Data data;
    private Path file;
    private MinecraftServer server;
    private int ticks;

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(this::load);
        ServerLifecycleEvents.SERVER_STOPPING.register(s -> save());

        ServerPlayConnectionEvents.JOIN.register((handler, sender, s) -> {
            ServerPlayer p = handler.player;
            touch(p);
            List<JsonElement> items = data.waiting.remove(id(p));
            if (items != null) {
                items.forEach(j -> give(p, decode(j)));
                say(p, "Something arrived while you were away.");
                save();
            }
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, s) -> touch(handler.player));

        // Item history: first use of a tool, and great kills
        PlayerBlockBreakEvents.AFTER.register((level, player, pos, state, blockEntity) -> {
            ItemStack tool = player.getMainHandItem();
            if (tool.isDamageableItem() && tool.getOrDefault(DataComponents.LORE, ItemLore.EMPTY).lines().isEmpty()) {
                addLore(tool, "First used by " + player.getName().getString());
            }
        });
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (!(source.getEntity() instanceof ServerPlayer p)) return;
            String type = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).getPath();
            String deed = switch (type) {
                case "ender_dragon" -> "slew the Ender Dragon";
                case "wither" -> "destroyed a Wither";
                case "warden" -> "felled a Warden";
                case "elder_guardian" -> "defeated an Elder Guardian";
                default -> null;
            };
            if (deed == null) return;
            ItemStack weapon = p.getMainHandItem();
            if (weapon.isDamageableItem()) addLore(weapon, p.getName().getString() + " " + deed);
            record(p.getName().getString() + " " + deed);
        });

        ServerTickEvents.END_SERVER_TICK.register(s -> {
            if (++ticks % 1200 == 0) decay();
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registry, environment) -> {
            dispatcher.register(Commands.literal("quest")
                .then(Commands.literal("post").executes(c -> postQuest(player(c.getSource()))))
                .then(Commands.literal("list").executes(c -> listQuests(player(c.getSource()))))
                .then(Commands.literal("complete").then(Commands.argument("id", IntegerArgumentType.integer(1))
                    .executes(c -> completeQuest(player(c.getSource()), IntegerArgumentType.getInteger(c, "id")))))
                .then(Commands.literal("cancel").then(Commands.argument("id", IntegerArgumentType.integer(1))
                    .executes(c -> cancelQuest(player(c.getSource()), IntegerArgumentType.getInteger(c, "id"))))));

            dispatcher.register(Commands.literal("mail")
                .then(Commands.literal("send").then(Commands.argument("player", EntityArgument.player())
                    .executes(c -> sendMail(player(c.getSource()), EntityArgument.getPlayer(c, "player")))))
                .then(Commands.literal("list").executes(c -> listMail(player(c.getSource()))))
                .then(Commands.literal("take").then(Commands.argument("id", IntegerArgumentType.integer(1))
                    .executes(c -> takeMail(player(c.getSource()), IntegerArgumentType.getInteger(c, "id")))))
                .then(Commands.literal("deliver").then(Commands.argument("id", IntegerArgumentType.integer(1))
                    .executes(c -> deliverMail(player(c.getSource()), IntegerArgumentType.getInteger(c, "id")))))
                .then(Commands.literal("drop").then(Commands.argument("id", IntegerArgumentType.integer(1))
                    .executes(c -> dropMail(player(c.getSource()), IntegerArgumentType.getInteger(c, "id"))))));

            dispatcher.register(Commands.literal("chronicle").executes(c -> chronicle(player(c.getSource()))));
            dispatcher.register(Commands.literal("homestead").executes(c -> claim(player(c.getSource()))));
        });
    }

    // Quests: reward in main hand, a sample of the wanted items in off hand
    private int postQuest(ServerPlayer p) {
        ItemStack reward = p.getMainHandItem();
        ItemStack wanted = p.getOffhandItem();
        if (reward.isEmpty() || wanted.isEmpty())
            return say(p, "Hold the reward in your main hand and a sample of what you want in your off hand.");
        Quest q = new Quest();
        q.id = data.nextId++;
        q.owner = id(p);
        q.ownerName = p.getName().getString();
        q.reward = encode(reward);
        q.wanted = encode(wanted);
        p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        data.quests.add(q);
        save();
        return say(p, "Quest #" + q.id + " posted.");
    }

    private int listQuests(ServerPlayer p) {
        if (data.quests.isEmpty()) return say(p, "There are no quests.");
        for (Quest q : data.quests)
            say(p, "#" + q.id + " " + q.ownerName + " wants " + describe(decode(q.wanted)) + " for " + describe(decode(q.reward)));
        return 1;
    }

    private int completeQuest(ServerPlayer p, int questId) {
        Quest q = data.quests.stream().filter(x -> x.id == questId).findFirst().orElse(null);
        if (q == null) return say(p, "No such quest.");
        if (q.owner.equals(id(p))) return say(p, "You cannot complete your own quest.");
        ItemStack wanted = decode(q.wanted);
        ItemStack reward = decode(q.reward);
        var inv = p.getInventory();
        int have = 0;
        for (int i = 0; i < inv.getContainerSize(); i++)
            if (ItemStack.isSameItemSameComponents(inv.getItem(i), wanted)) have += inv.getItem(i).getCount();
        if (have < wanted.getCount()) return say(p, "You need " + describe(wanted) + ".");
        int left = wanted.getCount();
        for (int i = 0; i < inv.getContainerSize() && left > 0; i++) {
            ItemStack s = inv.getItem(i);
            if (!ItemStack.isSameItemSameComponents(s, wanted)) continue;
            int n = Math.min(left, s.getCount());
            s.shrink(n);
            left -= n;
        }
        data.quests.remove(q);
        deliver(q.owner, wanted);
        give(p, reward);
        record(p.getName().getString() + " completed a quest for " + q.ownerName);
        return say(p, "Quest complete.");
    }

    private int cancelQuest(ServerPlayer p, int questId) {
        Quest q = data.quests.stream().filter(x -> x.id == questId && x.owner.equals(id(p))).findFirst().orElse(null);
        if (q == null) return say(p, "That is not your quest.");
        ItemStack reward = decode(q.reward);
        data.quests.remove(q);
        give(p, reward);
        save();
        return say(p, "Quest cancelled.");
    }

    // Mail: parcel in main hand, courier's pay (optional) in off hand
    private int sendMail(ServerPlayer p, ServerPlayer to) {
        ItemStack item = p.getMainHandItem();
        if (item.isEmpty()) return say(p, "Hold the parcel in your main hand.");
        if (to == p) return say(p, "You cannot mail yourself.");
        Parcel m = new Parcel();
        m.id = data.nextId++;
        m.from = id(p);
        m.fromName = p.getName().getString();
        m.to = id(to);
        m.toName = to.getName().getString();
        m.item = encode(item);
        ItemStack pay = p.getOffhandItem();
        if (!pay.isEmpty()) m.pay = encode(pay);
        p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        p.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
        data.parcels.add(m);
        save();
        return say(p, "Parcel #" + m.id + " is waiting for a courier.");
    }

    private int listMail(ServerPlayer p) {
        if (data.parcels.isEmpty()) return say(p, "The post office is empty.");
        for (Parcel m : data.parcels)
            say(p, "#" + m.id + " from " + m.fromName + " to " + m.toName
                + (m.pay == null ? "" : ", pays " + describe(decode(m.pay)))
                + (m.courier == null ? "" : " (on its way)"));
        return 1;
    }

    private Parcel parcel(int parcelId) {
        return data.parcels.stream().filter(x -> x.id == parcelId).findFirst().orElse(null);
    }

    private int takeMail(ServerPlayer p, int parcelId) {
        Parcel m = parcel(parcelId);
        if (m == null || m.courier != null) return say(p, "That parcel is not available.");
        if (m.from.equals(id(p)) || m.to.equals(id(p))) return say(p, "Someone else has to carry this one.");
        m.courier = id(p);
        save();
        return say(p, "Find " + m.toName + ", stand close and use /mail deliver " + m.id);
    }

    private int deliverMail(ServerPlayer p, int parcelId) {
        Parcel m = parcel(parcelId);
        if (m == null || !id(p).equals(m.courier)) return say(p, "You are not carrying that parcel.");
        ServerPlayer to = server.getPlayerList().getPlayer(UUID.fromString(m.to));
        if (to == null || to.level() != p.level() || to.distanceTo(p) > 5) return say(p, "Get closer to " + m.toName + ".");
        ItemStack item = decode(m.item);
        ItemStack pay = m.pay == null ? ItemStack.EMPTY : decode(m.pay);
        data.parcels.remove(m);
        give(to, item);
        give(p, pay);
        say(to, "A parcel from " + m.fromName + " has arrived.");
        save();
        return say(p, "Delivered.");
    }

    // Courier gives up a parcel, or the sender takes back one nobody is carrying
    private int dropMail(ServerPlayer p, int parcelId) {
        Parcel m = parcel(parcelId);
        if (m != null && id(p).equals(m.courier)) {
            m.courier = null;
            save();
            return say(p, "Returned to the post office.");
        }
        if (m != null && m.courier == null && m.from.equals(id(p))) {
            ItemStack item = decode(m.item);
            ItemStack pay = m.pay == null ? ItemStack.EMPTY : decode(m.pay);
            data.parcels.remove(m);
            give(p, item);
            give(p, pay);
            save();
            return say(p, "Parcel taken back.");
        }
        return say(p, "You cannot drop that parcel.");
    }

    // A written book of everything that has happened
    private int chronicle(ServerPlayer p) {
        if (data.history.isEmpty()) return say(p, "Nothing worth writing down has happened yet.");
        List<Filterable<Component>> pages = new ArrayList<>();
        for (int i = data.history.size() - 1; i >= 0 && pages.size() < 50; i--)
            pages.add(Filterable.passThrough(Component.literal(data.history.get(i))));
        ItemStack book = new ItemStack(Items.WRITTEN_BOOK);
        book.set(DataComponents.WRITTEN_BOOK_CONTENT,
            new WrittenBookContent(Filterable.passThrough("Chronicle"), "The World", 0, pages, true));
        give(p, book);
        return 1;
    }

    // Ruins: weathers stone around the homestead of long-absent players. Nothing is removed.
    private int claim(ServerPlayer p) {
        Claim c = new Claim();
        c.dimension = p.level().dimension().toString();
        c.x = p.blockPosition().getX();
        c.y = p.blockPosition().getY();
        c.z = p.blockPosition().getZ();
        c.lastSeen = System.currentTimeMillis();
        data.claims.put(id(p), c);
        save();
        return say(p, "This is now your homestead.");
    }

    private void decay() {
        long cutoff = System.currentTimeMillis() - RUIN_AFTER_DAYS * 86_400_000L;
        ThreadLocalRandom r = ThreadLocalRandom.current();
        data.claims.forEach((owner, c) -> {
            if (c.lastSeen > cutoff || server.getPlayerList().getPlayer(UUID.fromString(owner)) != null) return;
            for (ServerLevel level : server.getAllLevels()) {
                if (!level.dimension().toString().equals(c.dimension)) continue;
                for (int i = 0; i < 10; i++) {
                    BlockPos pos = new BlockPos(c.x + r.nextInt(-RUIN_RADIUS, RUIN_RADIUS + 1),
                        c.y + r.nextInt(-3, 10), c.z + r.nextInt(-RUIN_RADIUS, RUIN_RADIUS + 1));
                    if (!level.hasChunkAt(pos)) continue;
                    var state = level.getBlockState(pos);
                    if (state.is(Blocks.COBBLESTONE)) level.setBlockAndUpdate(pos, Blocks.MOSSY_COBBLESTONE.defaultBlockState());
                    else if (state.is(Blocks.STONE_BRICKS)) level.setBlockAndUpdate(pos,
                        (r.nextBoolean() ? Blocks.MOSSY_STONE_BRICKS : Blocks.CRACKED_STONE_BRICKS).defaultBlockState());
                }
            }
        });
    }

    // Helpers
    private static ServerPlayer player(CommandSourceStack source) throws CommandSyntaxException {
        return source.getPlayerOrException();
    }

    private static String id(ServerPlayer p) { return p.getUUID().toString(); }

    private static int say(ServerPlayer p, String text) {
        p.sendSystemMessage(Component.literal(text));
        return 1;
    }

    private static String describe(ItemStack s) {
        return s.getCount() + " " + s.getHoverName().getString();
    }

    private static void addLore(ItemStack stack, String text) {
        ItemLore lore = stack.getOrDefault(DataComponents.LORE, ItemLore.EMPTY);
        if (lore.lines().size() < 8) stack.set(DataComponents.LORE, lore.withLineAdded(Component.literal(text)));
    }

    private static void give(ServerPlayer p, ItemStack stack) {
        if (!stack.isEmpty()) p.getInventory().placeItemBackInInventory(stack, Prediction.SERVER_ONLY);
    }

    private void deliver(String owner, ItemStack stack) {
        ServerPlayer p = server.getPlayerList().getPlayer(UUID.fromString(owner));
        if (p != null) give(p, stack);
        else data.waiting.computeIfAbsent(owner, k -> new ArrayList<>()).add(encode(stack));
    }

    private JsonElement encode(ItemStack stack) {
        return ItemStack.CODEC.encodeStart(server.registryAccess().createSerializationContext(JsonOps.INSTANCE), stack).getOrThrow();
    }

    private ItemStack decode(JsonElement json) {
        return ItemStack.CODEC.parse(server.registryAccess().createSerializationContext(JsonOps.INSTANCE), json).getOrThrow();
    }

    private void record(String text) {
        data.history.add(LocalDate.now() + "\n\n" + text);
        save();
    }

    private void touch(ServerPlayer p) {
        Claim c = data.claims.get(id(p));
        if (c != null) {
            c.lastSeen = System.currentTimeMillis();
            save();
        }
    }

    private void load(MinecraftServer s) {
        server = s;
        file = s.getWorldPath(LevelResource.ROOT).resolve("legacy_smp.json");
        try {
            data = Files.exists(file) ? gson.fromJson(Files.readString(file), Data.class) : new Data();
        } catch (IOException e) {
            throw new RuntimeException("Could not read " + file, e);
        }
    }

    private void save() {
        try {
            Path tmp = file.resolveSibling("legacy_smp.json.tmp");
            Files.writeString(tmp, gson.toJson(data));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new RuntimeException("Could not save " + file, e);
        }
    }
}
