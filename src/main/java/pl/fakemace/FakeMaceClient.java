package pl.fakemace;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.command.argument.IdentifierArgumentType;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;

public class FakeMaceClient implements ClientModInitializer {

    private static final String MARK = "fakemace";

    /** Slot hotbaru -> dane fejkowego itemu */
    private static final Map<Integer, Entry> ENTRIES = new HashMap<>();

    private static final class Entry {
        final ItemStack original; // prawdziwy item (kopia)
        final ItemStack fake;     // fejkowa buława

        Entry(ItemStack original, ItemStack fake) {
            this.original = original;
            this.fake = fake;
        }
    }

    @Override
    public void onInitializeClient() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            register(dispatcher, "fakemace");
            register(dispatcher, "fakmace"); // alias z literówką, żeby działało obie wersje
        });
        ClientTickEvents.END_CLIENT_TICK.register(FakeMaceClient::tick);
    }

    private static void register(CommandDispatcher<FabricClientCommandSource> d, String name) {
        LiteralArgumentBuilder<FabricClientCommandSource> root = ClientCommandManager.literal(name)
                .executes(ctx -> makeMace(ctx.getSource()));

        root.then(ClientCommandManager.literal("clear")
                .executes(ctx -> clear(ctx.getSource())));

        root.then(ClientCommandManager.literal("enchant")
                .then(ClientCommandManager.argument("enchantment", IdentifierArgumentType.identifier())
                        .suggests((ctx, builder) -> {
                            MinecraftClient mc = MinecraftClient.getInstance();
                            if (mc.world != null) {
                                mc.world.getRegistryManager().getOrThrow(RegistryKeys.ENCHANTMENT)
                                        .getKeys().forEach(k -> {
                                            String s = k.getValue().toString();
                                            if (s.startsWith(builder.getRemaining())
                                                    || k.getValue().getPath().startsWith(builder.getRemaining())) {
                                                builder.suggest(s);
                                            }
                                        });
                            }
                            return builder.buildFuture();
                        })
                        .then(ClientCommandManager.argument("level", IntegerArgumentType.integer(1, 255))
                                .executes(ctx -> enchant(
                                        ctx.getSource(),
                                        ctx.getArgument("enchantment", Identifier.class),
                                        IntegerArgumentType.getInteger(ctx, "level"))))));

        d.register(root);
    }

    private static int makeMace(FabricClientCommandSource src) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null) return 0;
        PlayerInventory inv = mc.player.getInventory();
        int slot = inv.getSelectedSlot();
        ItemStack held = inv.getStack(slot);

        if (held.isEmpty()) {
            src.sendError(Text.literal("Musisz trzymać jakiś item!"));
            return 0;
        }

        Entry existing = ENTRIES.get(slot);
        ItemStack original = (existing != null) ? existing.original : held.copy();

        ItemStack fake = new ItemStack(Items.MACE, held.getCount());
        NbtCompound tag = new NbtCompound();
        tag.putBoolean(MARK, true);
        fake.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(tag));

        ENTRIES.put(slot, new Entry(original, fake));
        inv.setStack(slot, fake);
        src.sendFeedback(Text.literal("Fejkowa buława ustawiona (widzisz tylko Ty)."));
        return 1;
    }

    private static int enchant(FabricClientCommandSource src, Identifier id, int level) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null || mc.world == null) return 0;

        Entry entry = ENTRIES.get(mc.player.getInventory().getSelectedSlot());
        if (entry == null) {
            src.sendError(Text.literal("Najpierw użyj /fakemace na itemie w ręce."));
            return 0;
        }

        Optional<RegistryEntry.Reference<Enchantment>> opt = mc.world.getRegistryManager()
                .getOrThrow(RegistryKeys.ENCHANTMENT)
                .getOptional(RegistryKey.of(RegistryKeys.ENCHANTMENT, id));
        if (opt.isEmpty()) {
            src.sendError(Text.literal("Nie ma takiego enchantu: " + id));
            return 0;
        }

        entry.fake.addEnchantment(opt.get(), level); // poziom może być dowolny, np. 255
        mc.player.getInventory().setStack(mc.player.getInventory().getSelectedSlot(), entry.fake);
        src.sendFeedback(Text.literal("Dodano fejkowy enchant: " + id + " " + level));
        return 1;
    }

    private static int clear(FabricClientCommandSource src) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null) return 0;
        int slot = mc.player.getInventory().getSelectedSlot();
        Entry entry = ENTRIES.remove(slot);
        if (entry == null) {
            src.sendError(Text.literal("Ten slot nie ma fejkowego itemu."));
            return 0;
        }
        ItemStack back = entry.original.copy();
        back.setCount(mc.player.getInventory().getStack(slot).getCount());
        mc.player.getInventory().setStack(slot, back);
        src.sendFeedback(Text.literal("Przywrócono oryginalny item."));
        return 1;
    }

    /** Serwer co jakiś czas nadpisuje sloty prawdziwymi itemami - tu przywracamy fejka. */
    private static void tick(MinecraftClient mc) {
        if (mc.player == null) {
            ENTRIES.clear();
            return;
        }
        PlayerInventory inv = mc.player.getInventory();
        Iterator<Map.Entry<Integer, Entry>> it = ENTRIES.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Integer, Entry> e = it.next();
            int slot = e.getKey();
            Entry entry = e.getValue();
            ItemStack current = inv.getStack(slot);

            if (isFake(current)) continue;

            if (!current.isEmpty() && current.getItem() == entry.original.getItem()) {
                entry.fake.setCount(current.getCount());
                inv.setStack(slot, entry.fake);
            } else {
                it.remove(); // item został wyrzucony/przeniesiony/zmieniony
            }
        }
    }

    private static boolean isFake(ItemStack stack) {
        return !stack.isEmpty()
                && stack.getOrDefault(DataComponentTypes.CUSTOM_DATA, NbtComponent.DEFAULT).contains(MARK);
    }
}
