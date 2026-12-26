package fi.horror.subtle;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.Filterable;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ResolvableProfile;
import net.minecraft.world.item.component.WrittenBookContent;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.WallTorchBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.saveddata.SavedData;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.player.ItemFishedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.*;

@Mod(SubtleHorrorMod.MODID)
public class SubtleHorrorMod {
    public static final String MODID = "subtlehorror";
    private static final Random RANDOM = new Random();

    // Asetukset (säädettävissä lennossa /sh-komennoilla)
    private static boolean modEnabled = true;
    private static boolean caveEnabled = true;
    private static boolean redstoneEnabled = true;
    private static boolean fishingEnabled = true;

    private static double caveChance = 0.10;         // 10%
    private static double redstoneChance = 0.20;     // 20%
    private static double fishingHeadChance = 0.01;  // 1%
    private static double fishingBookChance = 0.05;  // 5%

    private static final int CAVE_CHECK_INTERVAL_TICKS = 20 * 120;      // 120 sek
    private static final int CAVE_COOLDOWN_TICKS = 20 * 60 * 10;        // 10 min
    private static final int REDSTONE_COOLDOWN_TICKS = 20 * 60 * 40;    // 40 min
    private static final int REDSTONE_DURATION_TICKS = 20 * 12;         // 12 sek

    private static int tickCounter = 0;
    private static long lastMidnightDay = -1;

    // Cooldownit ja aktiiviset tapahtumat
    private static final Map<UUID, Integer> caveCooldowns = new HashMap<>();
    private static final Map<UUID, Integer> redstoneCooldowns = new HashMap<>();
    private static final List<ScheduledAction> scheduledActions = new ArrayList<>();
    private static final Map<BlockPos, BlockState> activeRedstoneTorches = new HashMap<>();
    private static final Set<UUID> activeHorrorZombies = new HashSet<>();

    public SubtleHorrorMod() {
        NeoForge.EVENT_BUS.register(this);
    }

    // ==================== TICK & AJASTUS ====================

    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Post event) {
        MinecraftServer server = event.getServer();
        tickCounter++;

        // Suorita ajastetut toiminnot (ketjureaktiot & redstone-palautukset)
        Iterator<ScheduledAction> it = scheduledActions.iterator();
        while (it.hasNext()) {
            ScheduledAction action = it.next();
            action.ticksLeft--;
            if (action.ticksLeft <= 0) {
                action.runnable.run();
                it.remove();
            }
        }

        // Vähennä pelaajakohtaisia cooldowneja kerran sekunnissa (20 tickiä)
        if (tickCounter % 20 == 0) {
            caveCooldowns.replaceAll((id, val) -> Math.max(0, val - 20));
            redstoneCooldowns.replaceAll((id, val) -> Math.max(0, val - 20));
        }

        if (!modEnabled) return;

        // 1. Kaivosketjureaktion tarkistus joka 120s (2400 tickiä)
        if (caveEnabled && tickCounter % CAVE_CHECK_INTERVAL_TICKS == 0) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player.getY() < 0 && caveCooldowns.getOrDefault(player.getUUID(), 0) <= 0) {
                    if (RANDOM.nextDouble() < caveChance) {
                        if (triggerCaveChain(player.serverLevel(), player, false)) {
                            caveCooldowns.put(player.getUUID(), CAVE_COOLDOWN_TICKS);
                        }
                    }
                }
            }
        }

        // 2. Redstone-hetki keskiyöllä (dayTime % 24000 == 18000)
        if (redstoneEnabled) {
            ServerLevel overworld = server.overworld();
            long dayTime = overworld.getDayTime();
            long timeOfDay = dayTime % 24000;
            long currentDay = dayTime / 24000;

            if (timeOfDay >= 18000 && timeOfDay < 18040 && currentDay != lastMidnightDay) {
                lastMidnightDay = currentDay;
                for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                    if (player.getY() >= 0 && redstoneCooldowns.getOrDefault(player.getUUID(), 0) <= 0) {
                        if (RANDOM.nextDouble() < redstoneChance) {
                            if (triggerRedstoneEvent(player.serverLevel(), player)) {
                                redstoneCooldowns.put(player.getUUID(), REDSTONE_COOLDOWN_TICKS);
                            }
                        }
                    }
                }
            }
        }
    }

    // ==================== 1. KAIVOSKETJUREAKTIO (Y < 0) ====================

    private boolean triggerCaveChain(ServerLevel level, ServerPlayer player, boolean force) {
        if (!force && player.getY() >= 0) return false;

        BlockPos center = player.blockPosition();
        List<BlockPos> torches = findTorches(level, center, 16, 10);
        if (torches.isEmpty()) return false;

        // Järjestä kauimmasta lähimpään kohti pelaajaa
        torches.sort((a, b) -> Double.compare(b.distSqr(center), a.distSqr(center)));
        int count = Math.min(torches.size(), 6);

        for (int i = 0; i < count; i++) {
            BlockPos pos = torches.get(i);
            int delay = i * 24; // 1.2s välein
            scheduledActions.add(new ScheduledAction(delay, () -> {
                BlockState state = level.getBlockState(pos);
                if (state.is(Blocks.TORCH) || state.is(Blocks.WALL_TORCH)) {
                    level.destroyBlock(pos, true);
                    level.playSound(null, pos, SoundEvents.FIRE_EXTINGUISH, SoundSource.BLOCKS, 0.7f, 0.8f + RANDOM.nextFloat() * 0.3f);
                    level.sendParticles(ParticleTypes.SMOKE, pos.getX() + 0.5, pos.getY() + 0.6, pos.getZ() + 0.5, 8, 0.1, 0.1, 0.1, 0.02);
                }
            }));
        }

        // Lopuksi ambient.cave -ääni
        int finalDelay = count * 24 + 15;
        scheduledActions.add(new ScheduledAction(finalDelay, () ->
                level.playSound(null, player.blockPosition(), SoundEvents.AMBIENT_CAVE.value(), SoundSource.AMBIENT, 1.0f, 0.9f)
        ));

        return true;
    }

    // ==================== 2. REDSTONE-HETKI (Y >= 0, KESKIYÖ) ====================

    private boolean triggerRedstoneEvent(ServerLevel level, ServerPlayer targetPlayer) {
        BlockPos center = targetPlayer.blockPosition();
        List<BlockPos> torches = findTorches(level, center, 40, 16);

        // Vaihda soihdut redstone-soihduiksi (tallenna alkuperäinen tila)
        for (BlockPos pos : torches) {
            BlockState state = level.getBlockState(pos);
            if (!activeRedstoneTorches.containsKey(pos)) {
                activeRedstoneTorches.put(pos, state);
            }
            if (state.is(Blocks.TORCH)) {
                level.setBlock(pos, Blocks.REDSTONE_TORCH.defaultBlockState(), Block.UPDATE_ALL);
            } else if (state.is(Blocks.WALL_TORCH)) {
                Direction facing = state.getValue(WallTorchBlock.FACING);
                level.setBlock(pos, Blocks.REDSTONE_WALL_TORCH.defaultBlockState().setValue(WallTorchBlock.FACING, facing), Block.UPDATE_ALL);
            }
        }

        // Laske zombien määrä: 1 pelaaja = 3, 2 pelaajaa = 4, 3 pelaajaa = 5 (2 + pelaajamäärä)
        List<ServerPlayer> onlinePlayers = level.getServer().getPlayerList().getPlayers();
        int playerCount = Math.max(1, onlinePlayers.size());
        int zombieCount = 2 + playerCount;

        List<UUID> spawnedThisEvent = new ArrayList<>();

        for (int i = 0; i < zombieCount; i++) {
            Zombie zombie = new Zombie(level);
            // Aseta spawnauskohta pelaajan ympärille (7-12 blockin päähän)
            double angle = (2 * Math.PI / zombieCount) * i + RANDOM.nextDouble() * 0.5;
            double dist = 7.0 + RANDOM.nextDouble() * 5.0;
            double x = targetPlayer.getX() + Math.cos(angle) * dist;
            double z = targetPlayer.getZ() + Math.sin(angle) * dist;
            double y = targetPlayer.getY();

            zombie.moveTo(x, y, z, RANDOM.nextFloat() * 360f, 0f);
            zombie.setSilent(true);
            zombie.setNoAi(false);
            zombie.setTarget(targetPlayer);

            // 1000 HP
            if (zombie.getAttribute(Attributes.MAX_HEALTH) != null) {
                zombie.getAttribute(Attributes.MAX_HEALTH).setBaseValue(1000.0);
            }
            zombie.setHealth(1000.0f);

            // Näkymättömyys ilman partikkeleita
            zombie.addEffect(new MobEffectInstance(MobEffects.INVISIBILITY, REDSTONE_DURATION_TICKS + 40, 0, false, false, false));

            // Päähän satunnaisen paikalla olevan pelaajan pää
            ServerPlayer skinSource = onlinePlayers.get(RANDOM.nextInt(onlinePlayers.size()));
            ItemStack head = new ItemStack(Items.PLAYER_HEAD);
            head.set(DataComponents.PROFILE, new ResolvableProfile(skinSource.getGameProfile()));
            zombie.setItemSlot(EquipmentSlot.HEAD, head);
            zombie.setDropChance(EquipmentSlot.HEAD, 0.0f);

            // Estä palaminen auringonvalosta tai despawn
            zombie.setPersistenceRequired();

            level.addFreshEntity(zombie);
            activeHorrorZombies.add(zombie.getUUID());
            spawnedThisEvent.add(zombie.getUUID());
        }

        // 12 sekunnin päästä: poista zombit ja palauta soihdut
        scheduledActions.add(new ScheduledAction(REDSTONE_DURATION_TICKS, () -> {
            for (UUID zid : spawnedThisEvent) {
                var entity = level.getEntity(zid);
                if (entity != null) {
                    entity.discard();
                }
                activeHorrorZombies.remove(zid);
            }
            restoreTorches(level, torches);
        }));

        return true;
    }

    // Estää horror-zombien tappamisen tai vahingon (varotoimi 1000 HP lisäksi)
    @SubscribeEvent
    public void onLivingDamage(LivingDamageEvent.Pre event) {
        if (activeHorrorZombies.contains(event.getEntity().getUUID())) {
            event.setNewDamage(0f);
        }
    }

    private void restoreTorches(ServerLevel level, List<BlockPos> positions) {
        for (BlockPos pos : positions) {
            BlockState original = activeRedstoneTorches.remove(pos);
            if (original != null) {
                BlockState current = level.getBlockState(pos);
                if (current.is(Blocks.REDSTONE_TORCH) || current.is(Blocks.REDSTONE_WALL_TORCH)) {
                    level.setBlock(pos, original, Block.UPDATE_ALL);
                }
            }
        }
    }

    private void stopAllEvents(MinecraftServer server) {
        scheduledActions.clear();
        ServerLevel overworld = server.overworld();

        for (ServerLevel level : server.getAllLevels()) {
            for (UUID zid : new HashSet<>(activeHorrorZombies)) {
                var e = level.getEntity(zid);
                if (e != null) e.discard();
            }
        }
        activeHorrorZombies.clear();

        List<BlockPos> allPos = new ArrayList<>(activeRedstoneTorches.keySet());
        restoreTorches(overworld, allPos);
        activeRedstoneTorches.clear();
    }

    // ==================== 3. KALASTUS (STEVEN PÄÄ & KIRJA) ====================

    @SubscribeEvent
    public void onItemFished(ItemFishedEvent event) {
        if (!modEnabled || !fishingEnabled) return;
        if (!(event.getEntity() instanceof ServerPlayer player)) return;

        ServerLevel level = player.serverLevel();
        HorrorSavedData data = HorrorSavedData.get(level);

        // 1% mahdollisuus: Steven pää
        if (RANDOM.nextDouble() < fishingHeadChance) {
            ItemStack steveHead = new ItemStack(Items.PLAYER_HEAD);
            spawnItemForPlayer(level, player, steveHead);
            return;
        }

        // 5% mahdollisuus: Kirja "I see you..." (vain kerran per pelaaja)
        if (!data.hasFishedBook(player.getUUID()) && RANDOM.nextDouble() < fishingBookChance) {
            data.markBookFished(player.getUUID());
            ItemStack book = createHorrorBook();
            spawnItemForPlayer(level, player, book);
        }
    }

    private ItemStack createHorrorBook() {
        ItemStack book = new ItemStack(Items.WRITTEN_BOOK);
        List<Filterable<Component>> pages = List.of(
                Filterable.passThrough(Component.literal("I see you..."))
        );
        WrittenBookContent content = new WrittenBookContent(
                Filterable.passThrough("..."),
                "Unknown Entity",
                0,
                pages,
                true
        );
        book.set(DataComponents.WRITTEN_BOOK_CONTENT, content);
        return book;
    }

    private void spawnItemForPlayer(ServerLevel level, ServerPlayer player, ItemStack stack) {
        ItemEntity item = new ItemEntity(level, player.getX(), player.getY() + 0.5, player.getZ(), stack);
        item.setNoPickUpDelay();
        level.addFreshEntity(item);
    }

    // ==================== 4. KOMENNOT (/subtlehorror & /sh) ====================

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        var root = buildCommand("subtlehorror");
        var alias = buildCommand("sh");
        dispatcher.register(root);
        dispatcher.register(alias);
    }

    private com.mojang.brigadier.builder.LiteralArgumentBuilder<CommandSourceStack> buildCommand(String name) {
        return Commands.literal(name)
                .requires(src -> src.hasPermission(2))
                .executes(ctx -> sendHelp(ctx.getSource()))
                .then(Commands.literal("help").executes(ctx -> sendHelp(ctx.getSource())))
                .then(Commands.literal("stop").executes(ctx -> {
                    stopAllEvents(ctx.getSource().getServer());
                    ctx.getSource().sendSuccess(() -> Component.literal("§aKaikki aktiiviset tapahtumat pysäytetty, zombit poistettu ja soihdut palautettu."), true);
                    return 1;
                }))
                .then(Commands.literal("trigger")
                        .then(Commands.literal("cave")
                                .executes(ctx -> triggerCaveCmd(ctx.getSource(), ctx.getSource().getPlayerOrException()))
                                .then(Commands.argument("player", EntityArgument.player())
                                        .executes(ctx -> triggerCaveCmd(ctx.getSource(), EntityArgument.getPlayer(ctx, "player")))))
                        .then(Commands.literal("redstone")
                                .executes(ctx -> triggerRedstoneCmd(ctx.getSource(), ctx.getSource().getPlayerOrException()))
                                .then(Commands.argument("player", EntityArgument.player())
                                        .executes(ctx -> triggerRedstoneCmd(ctx.getSource(), EntityArgument.getPlayer(ctx, "player"))))))
                .then(Commands.literal("status")
                        .executes(ctx -> showStatus(ctx.getSource(), ctx.getSource().getPlayer()))
                        .then(Commands.argument("player", EntityArgument.player())
                                .executes(ctx -> showStatus(ctx.getSource(), EntityArgument.getPlayer(ctx, "player")))))
                .then(Commands.literal("cooldown")
                        .then(Commands.literal("reset")
                                .then(Commands.argument("type", StringArgumentType.word())
                                        .executes(ctx -> resetCooldown(ctx.getSource(), StringArgumentType.getString(ctx, "type"), ctx.getSource().getPlayerOrException()))
                                        .then(Commands.argument("player", EntityArgument.player())
                                                .executes(ctx -> resetCooldown(ctx.getSource(), StringArgumentType.getString(ctx, "type"), EntityArgument.getPlayer(ctx, "player")))))))
                .then(Commands.literal("toggle")
                        .then(Commands.argument("feature", StringArgumentType.word())
                                .executes(ctx -> toggleFeature(ctx.getSource(), StringArgumentType.getString(ctx, "feature")))))
                .then(Commands.literal("config")
                        .then(Commands.literal("chance")
                                .then(Commands.argument("type", StringArgumentType.word())
                                        .then(Commands.argument("value", DoubleArgumentType.doubleArg(0.0, 1.0))
                                                .executes(ctx -> setChance(ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "type"),
                                                        DoubleArgumentType.getDouble(ctx, "value")))))));
    }

    private int sendHelp(CommandSourceStack src) {
        src.sendSuccess(() -> Component.literal(
                "§6--- SubtleHorror Komennot ---\n" +
                "§e/sh help §7- Näyttää tämän ohjeen\n" +
                "§e/sh trigger cave [pelaaja] §7- Käynnistää kaivosketjun (pakottaa)\n" +
                "§e/sh trigger redstone [pelaaja] §7- Käynnistää 12s redstone-hetken ja zombit\n" +
                "§e/sh stop §7- Hätäjarru: siivoaa zombit ja palauttaa soihdut\n" +
                "§e/sh status [pelaaja] §7- Näyttää päälläolon ja cooldownit\n" +
                "§e/sh cooldown reset <cave|redstone|fishing|all> [pelaaja] §7- Nollaa ajastimet\n" +
                "§e/sh toggle <enabled|cave|redstone|fishing> §7- Kytkee päälle/pois\n" +
                "§e/sh config chance <cave|redstone|fishing_head|fishing_book> <0.0-1.0> §7- Säätää todennäköisyydet"
        ), false);
        return 1;
    }

    private int triggerCaveCmd(CommandSourceStack src, ServerPlayer target) {
        boolean ok = triggerCaveChain(target.serverLevel(), target, true);
        if (ok) {
            src.sendSuccess(() -> Component.literal("§aKaivosketju käynnistetty pelaajalle " + target.getName().getString()), true);
            return 1;
        }
        src.sendFailure(Component.literal("§cLäheltä ei löytynyt yhtään soihtua!"));
        return 0;
    }

    private int triggerRedstoneCmd(CommandSourceStack src, ServerPlayer target) {
        triggerRedstoneEvent(target.serverLevel(), target);
        src.sendSuccess(() -> Component.literal("§a12s redstone-hetki ja zombit käynnistetty pelaajalle " + target.getName().getString()), true);
        return 1;
    }

    private int showStatus(CommandSourceStack src, ServerPlayer target) {
        String msg = "§6SubtleHorror Status: §f" + (modEnabled ? "§aPÄÄLLÄ" : "§cPOIS") +
                "\n§7Cave: " + (caveEnabled ? "§aON" : "§cOFF") + " (" + (int)(caveChance * 100) + "%)" +
                " | Redstone: " + (redstoneEnabled ? "§aON" : "§cOFF") + " (" + (int)(redstoneChance * 100) + "%)" +
                " | Fishing: " + (fishingEnabled ? "§aON" : "§cOFF") +
                "\n§7Aktiivisia zombeja: §f" + activeHorrorZombies.size();
        if (target != null) {
            int cCd = caveCooldowns.getOrDefault(target.getUUID(), 0) / 20;
            int rCd = redstoneCooldowns.getOrDefault(target.getUUID(), 0) / 20;
            boolean hasBook = HorrorSavedData.get(target.serverLevel()).hasFishedBook(target.getUUID());
            msg += "\n§ePelaaja " + target.getName().getString() + "§7: Cave CD §f" + cCd + "s §7| Redstone CD §f" + rCd + "s §7| Kirja saatu: §f" + hasBook;
        }
        String finalMsg = msg;
        src.sendSuccess(() -> Component.literal(finalMsg), false);
        return 1;
    }

    private int resetCooldown(CommandSourceStack src, String type, ServerPlayer target) {
        UUID id = target.getUUID();
        switch (type.toLowerCase()) {
            case "cave" -> caveCooldowns.put(id, 0);
            case "redstone" -> redstoneCooldowns.put(id, 0);
            case "fishing" -> HorrorSavedData.get(target.serverLevel()).resetBookFished(id);
            case "all" -> {
                caveCooldowns.put(id, 0);
                redstoneCooldowns.put(id, 0);
                HorrorSavedData.get(target.serverLevel()).resetBookFished(id);
            }
            default -> {
                src.sendFailure(Component.literal("§cTuntematon tyyppi! Käytä: cave, redstone, fishing, all"));
                return 0;
            }
        }
        src.sendSuccess(() -> Component.literal("§aNollattu (" + type + ") pelaajalle " + target.getName().getString()), true);
        return 1;
    }

    private int toggleFeature(CommandSourceStack src, String feature) {
        boolean newState;
        switch (feature.toLowerCase()) {
            case "enabled" -> newState = (modEnabled = !modEnabled);
            case "cave" -> newState = (caveEnabled = !caveEnabled);
            case "redstone" -> newState = (redstoneEnabled = !redstoneEnabled);
            case "fishing" -> newState = (fishingEnabled = !fishingEnabled);
            default -> {
                src.sendFailure(Component.literal("§cKäytä: enabled, cave, redstone, fishing"));
                return 0;
            }
        }
        src.sendSuccess(() -> Component.literal("§e" + feature + " §7on nyt: " + (newState ? "§aPÄÄLLÄ" : "§cPOIS")), true);
        return 1;
    }

    private int setChance(CommandSourceStack src, String type, double val) {
        switch (type.toLowerCase()) {
            case "cave" -> caveChance = val;
            case "redstone" -> redstoneChance = val;
            case "fishing_head" -> fishingHeadChance = val;
            case "fishing_book" -> fishingBookChance = val;
            default -> {
                src.sendFailure(Component.literal("§cKäytä: cave, redstone, fishing_head, fishing_book"));
                return 0;
            }
        }
        src.sendSuccess(() -> Component.literal("§aAsetettu " + type + " todennäköisyydeksi " + (val * 100) + "%"), true);
        return 1;
    }

    // ==================== APUMETODIT & SAVEDDATA ====================

    private List<BlockPos> findTorches(ServerLevel level, BlockPos center, int radiusXZ, int radiusY) {
        List<BlockPos> found = new ArrayList<>();
        BlockPos.MutableBlockPos mPos = new BlockPos.MutableBlockPos();
        for (int x = -radiusXZ; x <= radiusXZ; x++) {
            for (int y = -radiusY; y <= radiusY; y++) {
                for (int z = -radiusXZ; z <= radiusXZ; z++) {
                    mPos.set(center.getX() + x, center.getY() + y, center.getZ() + z);
                    BlockState state = level.getBlockState(mPos);
                    if (state.is(Blocks.TORCH) || state.is(Blocks.WALL_TORCH)) {
                        found.add(mPos.immutable());
                    }
                }
            }
        }
        return found;
    }

    private static class ScheduledAction {
        int ticksLeft;
        final Runnable runnable;
        ScheduledAction(int ticksLeft, Runnable runnable) {
            this.ticksLeft = ticksLeft;
            this.runnable = runnable;
        }
    }

    public static class HorrorSavedData extends SavedData {
        private static final String NAME = "subtlehorror_data";
        private final Set<UUID> fishedBookPlayers = new HashSet<>();

        public static HorrorSavedData get(ServerLevel level) {
            return level.getServer().overworld().getDataStorage().computeIfAbsent(
                    new Factory<>(HorrorSavedData::new, HorrorSavedData::load, null), NAME);
        }

        public boolean hasFishedBook(UUID id) {
            return fishedBookPlayers.contains(id);
        }

        public void markBookFished(UUID id) {
            fishedBookPlayers.add(id);
            setDirty();
        }

        public void resetBookFished(UUID id) {
            fishedBookPlayers.remove(id);
            setDirty();
        }

        @Override
        public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
            ListTag list = new ListTag();
            for (UUID id : fishedBookPlayers) {
                list.add(StringTag.valueOf(id.toString()));
            }
            tag.put("fishedBooks", list);
            return tag;
        }

        public static HorrorSavedData load(CompoundTag tag, HolderLookup.Provider registries) {
            HorrorSavedData data = new HorrorSavedData();
            ListTag list = tag.getList("fishedBooks", Tag.TAG_STRING);
            for (int i = 0; i < list.size(); i++) {
                try {
                    data.fishedBookPlayers.add(UUID.fromString(list.getString(i)));
                } catch (IllegalArgumentException ignored) {}
            }
            return data;
        }
    }
}
