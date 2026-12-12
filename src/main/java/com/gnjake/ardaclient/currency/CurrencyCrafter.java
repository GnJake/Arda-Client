package com.gnjake.ardaclient.currency;

import com.gnjake.ardaclient.ArdaClient;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.recipebook.RecipeCollection;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.display.RecipeDisplay;
import net.minecraft.world.item.crafting.display.RecipeDisplayEntry;
import net.minecraft.world.item.crafting.display.RecipeDisplayId;
import net.minecraft.world.item.crafting.display.ShapedCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.ShapelessCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;

/**
 * Crafts currency up a step at a crafting table: 8 Bloodstones make a Zircon, 4 Zircon a Forged Tungsten and 2 Forged
 * Tungsten a Black Gem. When the server has sent the recipe to the recipe book, the server fills the grid itself, as
 * clicking the recipe there does. Otherwise it works the way a player would: picking up a stack and dragging it across
 * the recipe's slots, one action a tick. Either way the grid is checked after the server has had time to correct it,
 * and only then is the result taken.
 */
public final class CurrencyCrafter {
    public static final int RESULT_SLOT = 0;
    private static final int GRID_START = 1;
    private static final int INVENTORY_START = 10;
    /** Ticks to let the server correct the grid before checking it. */
    private static final int CHECK_AFTER = 4;
    /** Ticks to let the server fill the grid from the recipe book. */
    private static final int PLACE_AFTER = 10;
    /** Drags of one picked-up stack before deciding the server won't take it. */
    private static final int DRAGS = 3;
    /** Times the grid is refilled after the server corrected it, before giving up. */
    private static final int RETRIES = 5;
    /** Ticks to wait for the server to show the result, or to finish crafting, before giving up. */
    private static final int TIMEOUT = 40;
    /** Ticks to let the server's crafting reach the client before counting what it made. */
    private static final int SETTLE = 5;
    private static final long STATUS_FOR = 6_000L;

    private enum Phase { CLEAR, PLACE, FILL, CHECK, RESULT, SETTLE }

    private static final class Job {
        final int containerId;
        final boolean all;
        final Deque<ArdaCurrency> next = new ArrayDeque<>();
        final Map<ArdaCurrency, Integer> made = new EnumMap<>(ArdaCurrency.class);
        final Set<Integer> cleared = new HashSet<>();
        ArdaCurrency target;
        /** The target's recipe in the recipe book, or null to fill the grid by hand. */
        RecipeDisplayId recipe;
        /** The grid slots the recipe uses. */
        List<Integer> slots = List.of();
        /** Whether the server filled the grid this round, rather than this filling it by hand. */
        boolean placed;
        Phase phase = Phase.CLEAR;
        int source = -1;
        int drags;
        int waited;
        int retries;
        int before;

        Job(int containerId, boolean all, List<ArdaCurrency> targets) {
            this.containerId = containerId;
            this.all = all;
            this.next.addAll(targets);
            this.target = this.next.poll();
        }
    }

    private static Job job;
    private static String status = "";
    private static boolean failed;
    private static long statusAt;

    private CurrencyCrafter() {
    }

    /** The currency that makes this one, or null for Bloodstones. */
    public static ArdaCurrency ingredient(ArdaCurrency target) {
        return target.ordinal() == 0 ? null : ArdaCurrency.values()[target.ordinal() - 1];
    }

    /** How many of the ingredient one craft takes: 8, 4 or 2. */
    public static int needed(ArdaCurrency target) {
        return (int)(target.bloodstones / ingredient(target).bloodstones);
    }

    /** Fills the grid with one craft's worth of the recipe, or with {@code all}, crafts as many as possible. */
    public static void craft(ArdaCurrency target, boolean all) {
        start(List.of(target), all);
    }

    /** Turns all the currency into the highest coins it makes, keeping the change. */
    public static void allUp() {
        start(List.of(ArdaCurrency.ZIRCON, ArdaCurrency.FORGED_TUNGSTEN, ArdaCurrency.BLACK_GEM), true);
    }

    private static void start(List<ArdaCurrency> targets, boolean all) {
        Minecraft minecraft = Minecraft.getInstance();
        if (job != null || minecraft.player == null || !(minecraft.player.containerMenu instanceof CraftingMenu menu)) {
            return;
        }

        if (!menu.getCarried().isEmpty()) {
            fail("Put down the item you're holding first.");
            return;
        }

        job = new Job(menu.containerId, all, targets);
        status = "";
    }

    public static boolean busy() {
        return job != null;
    }

    /** What the last craft did or why it stopped, shown for a few seconds; empty when there's nothing to say. */
    public static String status(long now) {
        return job != null ? "Crafting..." : now - statusAt < STATUS_FOR ? status : "";
    }

    public static boolean failed() {
        return failed && job == null;
    }

    /** How many of a currency the player has in the open crafting menu: the inventory and the grid. */
    public static int count(CraftingMenu menu, ArdaCurrency currency) {
        return count(menu, currency, GRID_START);
    }

    private static int count(CraftingMenu menu, ArdaCurrency currency, int from) {
        int total = 0;
        for (int slot = from; slot < menu.slots.size(); slot++) {
            ItemStack stack = menu.getSlot(slot).getItem();
            if (ArdaCurrency.of(stack) == currency) {
                total += stack.getCount();
            }
        }

        return total;
    }

    public static void tick(Minecraft minecraft) {
        if (job == null) {
            return;
        }

        LocalPlayer player = minecraft.player;
        if (player == null || minecraft.gameMode == null || !(player.containerMenu instanceof CraftingMenu menu) || menu.containerId != job.containerId) {
            job = null;
            return;
        }

        if (job.phase == Phase.CHECK && job.waited > 0) {
            job.waited--;
            return;
        }

        // Steps that don't click run straight on; the first click ends the tick.
        for (int step = 0; step < 8 && job != null; step++) {
            if (step(minecraft, menu)) {
                return;
            }
        }
    }

    /** Takes one step of the job. Returns whether it clicked or is waiting, which ends the tick. */
    private static boolean step(Minecraft minecraft, CraftingMenu menu) {
        switch (job.phase) {
            case CLEAR -> {
                int slot = firstFilled(menu, job.cleared);
                if (slot >= 0) {
                    click(minecraft, menu, slot, 0, ContainerInput.QUICK_MOVE);
                    job.cleared.add(slot);
                    return true;
                }

                if (firstFilled(menu, Set.of()) >= 0) {
                    fail("Make room in your inventory first.");
                    return true;
                }

                job.cleared.clear();
                if (job.target == null) {
                    finish();
                    return true;
                }

                if (count(menu, ingredient(job.target), INVENTORY_START) < needed(job.target)) {
                    if (!job.all) {
                        fail("You need " + ingredient(job.target).amount(needed(job.target)) + ".");
                        return true;
                    }

                    job.target = job.next.poll();
                    return false;
                }

                aim(minecraft);
                job.retries = 0;
                job.phase = job.recipe != null ? Phase.PLACE : Phase.FILL;
                return false;
            }
            case PLACE -> {
                // As clicking the recipe in the recipe book does; with all, as shift-clicking it does.
                minecraft.gameMode.handlePlaceRecipe(menu.containerId, job.recipe, job.all);
                job.placed = true;
                job.waited = PLACE_AFTER;
                job.phase = Phase.CHECK;
                return true;
            }
            case FILL -> {
                return fill(minecraft, menu);
            }
            case CHECK -> {
                // The server has had time to correct the grid if it ignored any clicks.
                if (!menu.getCarried().isEmpty()) {
                    job.phase = Phase.FILL;
                    return false;
                }

                if (filled(menu)) {
                    if (!job.all) {
                        job = null;
                        return true;
                    }

                    job.before = count(menu, job.target, INVENTORY_START);
                    job.waited = 0;
                    job.phase = Phase.RESULT;
                    return false;
                }

                if (job.placed) {
                    // The server didn't fill the grid from the recipe book; fill it by hand from now on.
                    ArdaClient.LOG.info("Currency crafting: the recipe book didn't fill the grid for {}, grid {}", job.target.singular, describeGrid(menu));
                    job.recipe = null;
                    job.placed = false;
                    job.phase = Phase.FILL;
                    return false;
                }

                if (++job.retries > RETRIES || count(menu, ingredient(job.target)) < needed(job.target)) {
                    ArdaClient.LOG.info("Currency crafting: couldn't fill the grid for {}, grid {}", job.target.singular, describeGrid(menu));
                    fail("Couldn't fill the grid for " + job.target.singular + ".");
                    return true;
                }

                job.phase = Phase.FILL;
                return false;
            }
            case RESULT -> {
                if (ArdaCurrency.of(menu.getSlot(RESULT_SLOT).getItem()) == job.target) {
                    click(minecraft, menu, RESULT_SLOT, 0, ContainerInput.QUICK_MOVE);
                    job.waited = 0;
                    job.phase = Phase.SETTLE;
                } else if (++job.waited > TIMEOUT) {
                    ArdaClient.LOG.info("Currency crafting: no {} in the result slot, grid {}", job.target.singular, describeGrid(menu));
                    fail("The server didn't make " + job.target.singular + " from this.");
                }

                return true;
            }
            case SETTLE -> {
                if (++job.waited < SETTLE) {
                    return true;
                }

                int made = count(menu, job.target, INVENTORY_START) - job.before;
                if (made <= 0) {
                    if (job.waited > TIMEOUT) {
                        fail("Make room in your inventory first.");
                    }

                    return true;
                }

                job.made.merge(job.target, made, Integer::sum);
                if (count(menu, ingredient(job.target)) >= needed(job.target)) {
                    job.retries = 0;
                    job.placed = false;
                    job.phase = job.recipe != null ? Phase.PLACE : Phase.FILL;
                } else {
                    job.target = job.next.poll();
                    job.phase = Phase.CLEAR;
                }

                return true;
            }
        }

        return true;
    }

    /** Whether every slot the recipe needs holds the ingredient, and the rest of the grid is empty. */
    private static boolean filled(CraftingMenu menu) {
        for (int slot = GRID_START; slot < INVENTORY_START; slot++) {
            ItemStack stack = menu.getSlot(slot).getItem();
            boolean wanted = job.slots.contains(slot);
            if (wanted ? ArdaCurrency.of(stack) != ingredient(job.target) : !stack.isEmpty()) {
                return false;
            }
        }

        return true;
    }

    /**
     * One action towards filling the recipe's slots: one of the ingredient in each for a single craft, or as much as
     * fits for crafting all. It picks up the stack that suits the emptiest slot, drags it across the slots that want
     * more (which shares it out evenly), and puts back what's left. Returns whether it clicked.
     */
    private static boolean fill(Minecraft minecraft, CraftingMenu menu) {
        ArdaCurrency ingredient = ingredient(job.target);
        ItemStack carried = menu.getCarried();
        if (!carried.isEmpty()) {
            List<Integer> wanting = ArdaCurrency.of(carried) == ingredient ? wanting(menu, carried) : List.of();
            if (wanting.isEmpty()) {
                if (!stow(minecraft, menu)) {
                    fail("Make room in your inventory first.");
                }

                return true;
            }

            if (++job.drags > DRAGS) {
                // The server keeps handing the stack back instead of putting it in the grid.
                ArdaClient.LOG.info("Currency crafting: the server didn't take {} held {}, grid {}", carried.getCount(), carried.getHoverName().getString(), describeGrid(menu));
                stow(minecraft, menu);
                fail("The server wouldn't let " + ingredient.plural + " into the grid.");
                return true;
            }

            // A drag can't share out fewer items than slots, so it covers the emptiest slots first.
            List<Integer> slots = wanting.subList(0, Math.min(wanting.size(), carried.getCount()));
            drag(minecraft, menu, job.all ? AbstractContainerMenu.QUICKCRAFT_TYPE_CHARITABLE : AbstractContainerMenu.QUICKCRAFT_TYPE_GREEDY, slots);
            return true;
        }

        int emptiest = -1;
        for (int slot : job.slots) {
            ItemStack stack = menu.getSlot(slot).getItem();
            if (stack.getCount() < limit(menu, slot, stack) && (emptiest < 0 || stack.getCount() < menu.getSlot(emptiest).getItem().getCount())) {
                emptiest = slot;
            }
        }

        int from = emptiest < 0 ? -1 : find(menu, ingredient, menu.getSlot(emptiest).getItem());
        if (from < 0) {
            // Full, or nothing left that stacks with what's there: see what the server has.
            job.waited = CHECK_AFTER;
            job.phase = Phase.CHECK;
            return true;
        }

        click(minecraft, menu, from, 0, ContainerInput.PICKUP);
        job.source = from;
        job.drags = 0;
        return true;
    }

    /** The recipe's slots that can take more of the held stack, emptiest first. */
    private static List<Integer> wanting(CraftingMenu menu, ItemStack carried) {
        List<Integer> slots = new ArrayList<>();
        for (int slot : job.slots) {
            ItemStack stack = menu.getSlot(slot).getItem();
            if ((stack.isEmpty() || ItemStack.isSameItemSameComponents(stack, carried)) && stack.getCount() < limit(menu, slot, carried)) {
                slots.add(slot);
            }
        }

        slots.sort(Comparator.comparingInt(slot -> menu.getSlot(slot).getItem().getCount()));
        return slots;
    }

    /**
     * Looks up the target's recipe in the recipe book, and which grid slots it uses: a shaped recipe's own pattern, or
     * the first slots for a shapeless one or one the recipe book doesn't have.
     */
    private static void aim(Minecraft minecraft) {
        job.recipe = null;
        job.placed = false;
        job.slots = new ArrayList<>();
        RecipeDisplayEntry entry = recipe(minecraft, job.target);
        if (entry != null && entry.display() instanceof ShapedCraftingRecipeDisplay shaped) {
            for (int index = 0; index < shaped.ingredients().size(); index++) {
                if (!(shaped.ingredients().get(index) instanceof SlotDisplay.Empty)) {
                    job.slots.add(GRID_START + index / shaped.width() * 3 + index % shaped.width());
                }
            }
        }

        if (job.slots.size() != needed(job.target)) {
            job.slots.clear();
            for (int slot = GRID_START; slot < GRID_START + needed(job.target); slot++) {
                job.slots.add(slot);
            }
        }

        if (entry != null) {
            job.recipe = entry.id();
        }

        ArdaClient.LOG.info("Currency crafting: {} recipe {}, slots {}", job.target.singular,
            entry == null ? "not in the recipe book" : entry.display().getClass().getSimpleName() + " " + entry.id().index(), job.slots);
    }

    /** The recipe book's crafting recipe that makes the target from its ingredient, or null. */
    private static RecipeDisplayEntry recipe(Minecraft minecraft, ArdaCurrency target) {
        var context = SlotDisplayContext.fromLevel(minecraft.level);
        for (RecipeCollection collection : minecraft.player.getRecipeBook().getCollections()) {
            for (RecipeDisplayEntry entry : collection.getRecipes()) {
                RecipeDisplay display = entry.display();
                List<SlotDisplay> ingredients = display instanceof ShapedCraftingRecipeDisplay shaped ? shaped.ingredients()
                    : display instanceof ShapelessCraftingRecipeDisplay shapeless ? shapeless.ingredients() : null;
                if (ingredients == null || ArdaCurrency.of(display.result().resolveForFirstStack(context)) != target) {
                    continue;
                }

                boolean matches = ingredients.stream().allMatch(slot -> slot instanceof SlotDisplay.Empty
                    || ArdaCurrency.of(slot.resolveForFirstStack(context)) == ingredient(target));
                if (matches) {
                    return entry;
                }
            }
        }

        return null;
    }

    /** How many a grid slot should hold: one for a single craft, a full stack for crafting all. */
    private static int limit(CraftingMenu menu, int slot, ItemStack stack) {
        return job.all ? menu.getSlot(slot).getMaxStackSize(stack.isEmpty() ? new ItemStack(Items.CLOCK) : stack) : 1;
    }

    /** Drags the held stack across slots, as a player does: shared out evenly, or one each. */
    private static void drag(Minecraft minecraft, CraftingMenu menu, int type, List<Integer> slots) {
        int outside = AbstractContainerMenu.SLOT_CLICKED_OUTSIDE;
        click(minecraft, menu, outside, AbstractContainerMenu.getQuickcraftMask(AbstractContainerMenu.QUICKCRAFT_HEADER_START, type), ContainerInput.QUICK_CRAFT);
        for (int slot : slots) {
            click(minecraft, menu, slot, AbstractContainerMenu.getQuickcraftMask(AbstractContainerMenu.QUICKCRAFT_HEADER_CONTINUE, type), ContainerInput.QUICK_CRAFT);
        }

        click(minecraft, menu, outside, AbstractContainerMenu.getQuickcraftMask(AbstractContainerMenu.QUICKCRAFT_HEADER_END, type), ContainerInput.QUICK_CRAFT);
    }

    /** An inventory slot with the ingredient that stacks with {@code like}, or any of it when {@code like} is empty. */
    private static int find(CraftingMenu menu, ArdaCurrency ingredient, ItemStack like) {
        for (int slot = INVENTORY_START; slot < menu.slots.size(); slot++) {
            ItemStack stack = menu.getSlot(slot).getItem();
            if (ArdaCurrency.of(stack) == ingredient && (like.isEmpty() || ItemStack.isSameItemSameComponents(stack, like))) {
                return slot;
            }
        }

        return -1;
    }

    /** Puts the held stack back where it came from, or anywhere in the inventory it fits. */
    private static boolean stow(Minecraft minecraft, CraftingMenu menu) {
        ItemStack carried = menu.getCarried();
        int target = -1;
        if (job.source >= INVENTORY_START && fits(menu, job.source, carried)) {
            target = job.source;
        }

        for (int slot = INVENTORY_START; target < 0 && slot < menu.slots.size(); slot++) {
            ItemStack stack = menu.getSlot(slot).getItem();
            if (!stack.isEmpty() && fits(menu, slot, carried)) {
                target = slot;
            }
        }

        for (int slot = INVENTORY_START; target < 0 && slot < menu.slots.size(); slot++) {
            if (menu.getSlot(slot).getItem().isEmpty()) {
                target = slot;
            }
        }

        if (target < 0) {
            return false;
        }

        click(minecraft, menu, target, 0, ContainerInput.PICKUP);
        return true;
    }

    private static boolean fits(CraftingMenu menu, int slot, ItemStack carried) {
        ItemStack stack = menu.getSlot(slot).getItem();
        return stack.isEmpty() || ItemStack.isSameItemSameComponents(stack, carried) && stack.getCount() < menu.getSlot(slot).getMaxStackSize(stack);
    }

    private static int firstFilled(CraftingMenu menu, Set<Integer> skip) {
        for (int slot = GRID_START; slot < INVENTORY_START; slot++) {
            if (!skip.contains(slot) && !menu.getSlot(slot).getItem().isEmpty()) {
                return slot;
            }
        }

        return -1;
    }

    private static void click(Minecraft minecraft, CraftingMenu menu, int slot, int button, ContainerInput input) {
        minecraft.gameMode.handleContainerInput(menu.containerId, slot, button, input, minecraft.player);
    }

    private static String describeGrid(CraftingMenu menu) {
        StringBuilder grid = new StringBuilder();
        for (int slot = GRID_START; slot < INVENTORY_START; slot++) {
            ItemStack stack = menu.getSlot(slot).getItem();
            grid.append(slot == GRID_START ? "" : ", ").append(stack.isEmpty() ? "-" : stack.getCount() + " " + stack.getHoverName().getString());
        }

        return grid.toString();
    }

    private static void finish() {
        StringBuilder made = new StringBuilder();
        job.made.forEach((currency, count) -> made.append(made.isEmpty() ? "Made " : ", ").append(currency.amount(count)));
        status = made.isEmpty() ? "Nothing to craft." : made.toString();
        failed = false;
        statusAt = System.currentTimeMillis();
        job = null;
    }

    private static void fail(String reason) {
        String made = "";
        if (job != null && !job.made.isEmpty()) {
            finish();
            made = status + ". ";
        }

        status = made + reason;
        failed = true;
        statusAt = System.currentTimeMillis();
        job = null;
    }
}
