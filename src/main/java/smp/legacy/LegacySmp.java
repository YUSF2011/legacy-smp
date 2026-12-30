package smp.legacy;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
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
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.Filterable;
import net.minecraft.util.Prediction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.component.WrittenBookContent;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

public class LegacySmp implements ModInitializer {
    // Settings you may want to change
    private static final int RUIN_AFTER_DAYS = 14;
    private static final int RUIN_RADIUS = 12;

    static class Quest { int id; String owner, ownerName; JsonElement reward, wanted; }
    static class Parcel { int id; String from, fromName, to, toName, courier; JsonElement item, pay; }
    static class Claim { String dimension; int x, y, z; long lastSeen; }
    static class Part { int x, y, z; JsonElement state; }
    static class Blueprint {
        int id, sales;
        String owner, ownerName, name;
        JsonElement price;
        List<Part> parts = new ArrayList<>();
        Set<String> buyers = new HashSet<>();
    }
    private final Map<String, BlockPos> pos1 = new HashMap<>();
    private final Map<String, BlockPos> pos2 = new HashMap<>();

    static class Data {
        List<Blueprint> blueprints = new ArrayList<>();
        int nextId = 1;
        List<Quest> quests = new ArrayList<>();
        List<Parcel> parcels = new ArrayList<>();
        List<String> history = new ArrayList<>();
        Set<String> names = new HashSet<>();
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
            if (tool.isDamageableItem() && !hasLore(tool, "First used by ")) {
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
            s.getPlayerList().getPlayers().forEach(this::stampCrafted);
            if (ticks % 20 == 0) s.getPlayerList().getPlayers().forEach(this::checkNames);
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

            dispatcher.register(Commands.literal("blueprint")
                .then(Commands.literal("pos1").executes(c -> corner(player(c.getSource()), pos1, 1)))
                .then(Commands.literal("pos2").executes(c -> corner(player(c.getSource()), pos2, 2)))
                .then(Commands.literal("save").then(Commands.argument("name", StringArgumentType.greedyString())
                    .executes(c -> saveBlueprint(player(c.getSource()), StringArgumentType.getString(c, "name")))))
                .then(Commands.literal("shop").executes(c -> shop(player(c.getSource()))))
                .then(Commands.literal("info").then(Commands.argument("id", IntegerArgumentType.integer(1))
                    .executes(c -> blueprintInfo(player(c.getSource()), IntegerArgumentType.getInteger(c, "id")))))
                .then(Commands.literal("buy").then(Commands.argument("id", IntegerArgumentType.integer(1))
                    .executes(c -> buyBlueprint(player(c.getSource()), IntegerArgumentType.getInteger(c, "id")))))
                .then(Commands.literal("preview").then(Commands.argument("id", IntegerArgumentType.integer(1))
                    .executes(c -> previewBlueprint(player(c.getSource()), IntegerArgumentType.getInteger(c, "id")))))
                .then(Commands.literal("paste").then(Commands.argument("id", IntegerArgumentType.integer(1))
                    .executes(c -> pasteBlueprint(player(c.getSource()), IntegerArgumentType.getInteger(c, "id")))))
                .then(Commands.literal("remove").then(Commands.argument("id", IntegerArgumentType.integer(1))
                    .executes(c -> removeBlueprint(player(c.getSource()), IntegerArgumentType.getInteger(c, "id"))))));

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

    // Unique names: the first item seen with a name keeps it, capitals ignored
    private void checkNames(ServerPlayer p) {
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            Component custom = stack.get(DataComponents.CUSTOM_NAME);
            if (custom == null) continue;
            String name = custom.getString().trim().toLowerCase(Locale.ROOT);
            String mark = stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY)
                .copyTag().getStringOr("legacy_smp_name", "");
            if (mark.equals(name)) continue;
            if (data.names.add(name)) {
                CustomData.update(DataComponents.CUSTOM_DATA, stack, tag -> tag.putString("legacy_smp_name", name));
                save();
            } else {
                stack.remove(DataComponents.CUSTOM_NAME);
                say(p, "The name \"" + custom.getString() + "\" is already taken.");
            }
        }
    }

    // Stamps tools, weapons and armor while they sit in the crafting result slot
    private void stampCrafted(ServerPlayer p) {
        var menu = p.containerMenu;
        if (!(menu instanceof CraftingMenu || menu instanceof InventoryMenu)) return;
        ItemStack result = menu.getSlot(0).getItem();
        if (result.isEmpty() || !result.isDamageableItem() || hasLore(result, "Forged by ")) return;
        addLore(result, "Forged by " + p.getName().getString() + " since " + LocalDate.now());
    }

    private static boolean hasLore(ItemStack stack, String start) {
        return stack.getOrDefault(DataComponents.LORE, ItemLore.EMPTY).lines().stream()
            .anyMatch(line -> line.getString().startsWith(start));
    }

    // Blueprint shop
    private int corner(ServerPlayer p, Map<String, BlockPos> corners, int number) {
        corners.put(id(p), p.blockPosition());
        return say(p, "Corner " + number + " set at your feet.");
    }

    // Only simple building blocks, so nothing can be duplicated by pasting
    private static boolean allowed(ServerLevel level, BlockPos pos, BlockState state) {
        if (state.isAir() || state.hasBlockEntity() || !state.getFluidState().isEmpty()) return false;
        if (state.is(Blocks.RESPAWN_ANCHOR)) return false;
        if (!(state.getBlock().asItem() instanceof BlockItem item) || item.getBlock() != state.getBlock()) return false;
        var block = state.getBlock();
        return block instanceof SlabBlock || block instanceof StairBlock || block instanceof FenceBlock
            || block instanceof WallBlock || block instanceof IronBarsBlock || state.isCollisionShapeFullBlock(level, pos);
    }

    private int saveBlueprint(ServerPlayer p, String name) {
        BlockPos a = pos1.get(id(p)), b = pos2.get(id(p));
        if (a == null || b == null) return say(p, "Use /blueprint pos1 and /blueprint pos2 first.");
        ItemStack price = p.getMainHandItem();
        if (price.isEmpty()) return say(p, "Hold the price in your main hand, for example 5 diamonds.");
        BlockPos min = new BlockPos(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()));
        long sx = Math.abs(a.getX() - b.getX()) + 1L, sy = Math.abs(a.getY() - b.getY()) + 1L, sz = Math.abs(a.getZ() - b.getZ()) + 1L;
        if (sx > 32 || sy > 32 || sz > 32 || sx * sy * sz > 4096) return say(p, "Too big. The limit is 4096 blocks and 32 per side.");
        ServerLevel level = (ServerLevel) p.level();
        Blueprint bp = new Blueprint();
        for (int x = 0; x < sx; x++)
            for (int y = 0; y < sy; y++)
                for (int z = 0; z < sz; z++) {
                    BlockPos pos = min.offset(x, y, z);
                    if (!level.hasChunkAt(pos)) return say(p, "Stand closer to the whole build.");
                    BlockState state = level.getBlockState(pos);
                    if (!allowed(level, pos, state)) continue;
                    Part part = new Part();
                    part.x = x; part.y = y; part.z = z;
                    part.state = BlockState.CODEC.encodeStart(JsonOps.INSTANCE, state).getOrThrow();
                    bp.parts.add(part);
                }
        if (bp.parts.isEmpty()) return say(p, "There is nothing there that can be saved.");
        bp.id = data.nextId++;
        bp.owner = id(p);
        bp.ownerName = p.getName().getString();
        bp.name = name;
        bp.price = encode(price);
        data.blueprints.add(bp);
        save();
        return say(p, "Blueprint #" + bp.id + " is in the shop with " + bp.parts.size() + " blocks.");
    }

    private Blueprint blueprint(int blueprintId) {
        return data.blueprints.stream().filter(x -> x.id == blueprintId).findFirst().orElse(null);
    }

    private static boolean owns(ServerPlayer p, Blueprint bp) {
        return bp.owner.equals(id(p)) || bp.buyers.contains(id(p));
    }

    private int shop(ServerPlayer p) {
        if (data.blueprints.isEmpty()) return say(p, "The blueprint shop is empty.");
        data.blueprints.stream().sorted((a, b) -> b.sales - a.sales).forEach(bp ->
            say(p, "#" + bp.id + " " + bp.name + " by " + bp.ownerName + " for " + describe(decode(bp.price))
                + " (" + bp.sales + " sold)" + (owns(p, bp) ? " [yours]" : "")));
        return 1;
    }

    private static BlockState stateOf(Part part) {
        return BlockState.CODEC.parse(JsonOps.INSTANCE, part.state).getOrThrow();
    }

    private static Map<Item, Integer> materials(Blueprint bp) {
        Map<Item, Integer> needed = new LinkedHashMap<>();
        for (Part part : bp.parts) {
            BlockState state = stateOf(part);
            boolean twoSlabs = state.hasProperty(BlockStateProperties.SLAB_TYPE)
                && state.getValue(BlockStateProperties.SLAB_TYPE) == SlabType.DOUBLE;
            needed.merge(state.getBlock().asItem(), twoSlabs ? 2 : 1, Integer::sum);
        }
        return needed;
    }

    private static int count(ServerPlayer p, ItemStack sample) {
        var inv = p.getInventory();
        int have = 0;
        for (int i = 0; i < inv.getContainerSize(); i++)
            if (ItemStack.isSameItemSameComponents(inv.getItem(i), sample)) have += inv.getItem(i).getCount();
        return have;
    }

    private static void take(ServerPlayer p, ItemStack sample, int amount) {
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize() && amount > 0; i++) {
            ItemStack stack = inv.getItem(i);
            if (!ItemStack.isSameItemSameComponents(stack, sample)) continue;
            int n = Math.min(amount, stack.getCount());
            stack.shrink(n);
            amount -= n;
        }
    }

    private int blueprintInfo(ServerPlayer p, int blueprintId) {
        Blueprint bp = blueprint(blueprintId);
        if (bp == null) return say(p, "No such blueprint.");
        say(p, bp.name + " needs:");
        materials(bp).forEach((item, amount) -> {
            ItemStack sample = new ItemStack(item);
            say(p, amount + " " + sample.getHoverName().getString() + " (you have " + count(p, sample) + ")");
        });
        return 1;
    }

    private int buyBlueprint(ServerPlayer p, int blueprintId) {
        Blueprint bp = blueprint(blueprintId);
        if (bp == null) return say(p, "No such blueprint.");
        if (owns(p, bp)) return say(p, "You already have it.");
        ItemStack price = decode(bp.price);
        if (count(p, price) < price.getCount()) return say(p, "You need " + describe(price) + ".");
        take(p, price, price.getCount());
        bp.buyers.add(id(p));
        bp.sales++;
        deliver(bp.owner, price);
        save();
        return say(p, "Bought. Use /blueprint preview " + bp.id + " to see where it goes.");
    }

    private int previewBlueprint(ServerPlayer p, int blueprintId) {
        Blueprint bp = blueprint(blueprintId);
        if (bp == null) return say(p, "No such blueprint.");
        ServerLevel level = (ServerLevel) p.level();
        BlockPos origin = p.blockPosition().offset(1, 0, 1);
        for (Part part : bp.parts) {
            BlockPos pos = origin.offset(part.x, part.y, part.z);
            level.sendParticles(ParticleTypes.HAPPY_VILLAGER, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, 1, 0, 0, 0, 0);
        }
        return say(p, "The sparkles show where it will be built.");
    }

    private int pasteBlueprint(ServerPlayer p, int blueprintId) {
        Blueprint bp = blueprint(blueprintId);
        if (bp == null) return say(p, "No such blueprint.");
        if (!owns(p, bp)) return say(p, "Buy it first with /blueprint buy " + bp.id);
        if (!p.getAbilities().mayBuild) return say(p, "You cannot build here.");
        ServerLevel level = (ServerLevel) p.level();
        BlockPos origin = p.blockPosition().offset(1, 0, 1);
        for (Part part : bp.parts) {
            BlockPos pos = origin.offset(part.x, part.y, part.z);
            if (!level.hasChunkAt(pos) || !level.getBlockState(pos).canBeReplaced())
                return say(p, "Something is in the way. Find a clear spot.");
        }
        Map<Item, Integer> needed = materials(bp);
        for (var entry : needed.entrySet())
            if (count(p, new ItemStack(entry.getKey())) < entry.getValue())
                return say(p, "Not enough materials. Check /blueprint info " + bp.id);
        needed.forEach((item, amount) -> take(p, new ItemStack(item), amount));
        for (Part part : bp.parts)
            level.setBlock(origin.offset(part.x, part.y, part.z), stateOf(part), 2 | 16);
        return say(p, "Built " + bp.name + ".");
    }

    private int removeBlueprint(ServerPlayer p, int blueprintId) {
        Blueprint bp = blueprint(blueprintId);
        if (bp == null || !bp.owner.equals(id(p))) return say(p, "That is not your blueprint.");
        data.blueprints.remove(bp);
        save();
        return say(p, "Removed from the shop.");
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
