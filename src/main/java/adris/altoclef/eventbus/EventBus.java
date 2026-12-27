package adris.altoclef.eventbus;

import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import net.minecraft.util.Pair;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.Consumer;

/**
 * Per-bot isolated event bus, backed by BotTungstenContext via TungstenRuntime.
 */
@SuppressWarnings({"rawtypes", "unchecked"})
public class EventBus {

    private static final EventBus FALLBACK = new EventBus();

    private final HashMap<Class, List<Subscription>> topics = new HashMap<>();
    private final List<Pair<Class, Subscription>> toAdd = new ArrayList<>();
    private boolean lock;

    private static EventBus active() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null ? ctx.eventBus() : FALLBACK;
    }

    public static <T> void publish(T event) {
        active().publishLocal(event);
    }

    public static <T> Subscription<T> subscribe(Class<T> type, Consumer<T> consumeEvent) {
        return active().subscribeLocal(type, consumeEvent);
    }

    public static <T> void unsubscribe(Subscription<T> subscription) {
        if (subscription != null) {
            subscription.delete();
        }
    }

    public <T> void publishLocal(T event) {
        Class type = event.getClass();

        for (Pair<Class, Subscription> pending : toAdd) {
            subscribeInternal(pending.getLeft(), pending.getRight());
        }
        toAdd.clear();

        if (topics.containsKey(type)) {
            List<Subscription> subscribers = topics.get(type);
            List<Subscription> toDelete = new ArrayList<>();

            lock = true;
            for (Subscription subRaw : subscribers) {
                Subscription<T> sub;
                try {
                    sub = (Subscription<T>) subRaw;
                    if (sub.shouldDelete()) {
                        toDelete.add(sub);
                    } else {
                        sub.accept(event);
                    }
                } catch (ClassCastException e) {
                    System.err.println("TRIED PUBLISHING MISMAPPED EVENT: " + event);
                    e.printStackTrace();
                }
            }
            lock = false;
            subscribers.removeAll(toDelete);
        }
    }

    private <T> void subscribeInternal(Class<T> type, Subscription<T> sub) {
        if (!topics.containsKey(type)) {
            topics.put(type, new ArrayList<>());
        }
        topics.get(type).add(sub);
    }

    public <T> Subscription<T> subscribeLocal(Class<T> type, Consumer<T> consumeEvent) {
        Subscription<T> sub = new Subscription<>(consumeEvent);
        if (lock) {
            toAdd.add(new Pair<>(type, sub));
        } else {
            subscribeInternal(type, sub);
        }
        return sub;
    }
}
