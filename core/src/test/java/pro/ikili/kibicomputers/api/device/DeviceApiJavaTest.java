package pro.ikili.kibicomputers.api.device;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** デバイスの公開 API（#65）が Java から自然に使えること（コンパイルできることが検査になる） */
class DeviceApiJavaTest {
    /** 他 MOD の作者が書くデバイス。onAttached・onDetached は書かずに済む */
    static final class Reactor implements Device {
        private long heat = 42;

        private final DeviceMethods methods = DeviceMethods.builder()
            .mainThread("get-heat", (ctx, args) -> new DeviceValue[] {DeviceValue.of(heat)})
            .direct("add", (ctx, args) -> {
                ctx.consumeFuel(10);
                return new DeviceValue[] {DeviceValue.of(args.getLong(0) + args.getLong(1))};
            })
            .direct("fail", (ctx, args) -> {
                throw new DeviceException("overheated");
            })
            // 配列と表の引数の受け取り方（#1293）。取り出しの振る舞いは DeviceValueTest が確かめる
            .direct("load-rods", (ctx, args) -> {
                List<DeviceValue> slots = args.getList(0);
                DeviceTable options = args.getTable(1);
                long total = options.get("extra").getType() == DeviceValue.Type.INTEGER ? options.get("extra").asLong() : 0;
                for (DeviceValue slot : slots) total += slot.asTable().get("count").asLong();
                return new DeviceValue[] {DeviceValue.of(total)};
            })
            .build();

        @Override
        public String getKind() {
            return "mymod:reactor";
        }

        @Override
        public DeviceMethods getMethods() {
            return methods;
        }
    }

    /** 種類を switch で読む（default を必ず書く） */
    static String describe(DeviceValue value) {
        switch (value.getType()) {
            case NONE:
                return "none";
            case INTEGER:
                return "integer " + value.asLong();
            case FLOAT:
                return "float " + value.asDouble();
            case BOOLEAN:
                return "boolean " + value.asBoolean();
            case TEXT:
                return "text " + value.asText();
            case BYTES:
                return "bytes " + value.asBytes().length;
            default:
                return "unknown";
        }
    }

    @Test
    void deviceCanBeWrittenInJava() {
        Reactor reactor = new Reactor();
        assertEquals("mymod:reactor", reactor.getKind());
        assertEquals(List.of("get-heat", "add", "fail", "load-rods"), reactor.getMethods().getNames());
        // 既定のメソッドは書かなくても呼べる
        DeviceContext context = new DeviceContext() {
            @Override
            public String getAddress() {
                return "00000000-0000-4000-8000-000000000001";
            }

            @Override
            public boolean postEvent(String kind, DeviceValue... values) {
                return true;
            }
        };
        reactor.onAttached(context);
        reactor.onDetached(context);
        assertTrue(context.postEvent("heat-changed", DeviceValue.of(1), DeviceValue.of("hot")));
    }

    @Test
    void valuesFromJava() {
        assertEquals("none", describe(DeviceValue.none()));
        assertEquals("integer 5", describe(DeviceValue.of(5)));
        assertEquals("float 1.5", describe(DeviceValue.of(1.5)));
        assertEquals("boolean true", describe(DeviceValue.of(true)));
        assertEquals("text hi", describe(DeviceValue.of("hi")));
        byte[] raw = "ab".getBytes(StandardCharsets.UTF_8);
        DeviceValue bytes = DeviceValue.of(raw);
        raw[0] = 'x';
        assertArrayEquals("ab".getBytes(StandardCharsets.UTF_8), bytes.asBytes(), "作るときに写す");
        assertEquals(DeviceValue.Type.BYTES, bytes.getType());
        assertThrows(IllegalStateException.class, () -> DeviceValue.of(1).asText());
        assertEquals(DeviceValue.of(7), DeviceValue.of(7));
        assertSame(DeviceValue.none(), DeviceValue.none());
    }

    @Test
    void methodsAndBuilderFromJava() {
        DeviceMethods empty = DeviceMethods.empty();
        assertTrue(empty.getNames().isEmpty());
        DeviceMethods.Builder builder = DeviceMethods.builder();
        DeviceMethodHandler handler = (ctx, args) -> new DeviceValue[0];
        builder.direct("ok", handler);
        assertThrows(IllegalArgumentException.class, () -> builder.direct("ok", handler));
        assertThrows(IllegalArgumentException.class, () -> builder.mainThread("Bad", handler));
        assertNotNull(builder.build());
    }

    /** 配列と表の値の作り方・読み方（#1293）。引数で受け取る書き方は Reactor の load-rods */
    @Test
    void listsAndTablesFromJava() {
        DeviceTable slot = DeviceTable.builder()
            .put("name", DeviceValue.of("minecraft:stone"))
            .put("count", DeviceValue.of(64))
            .build();
        DeviceValue[] result = new DeviceValue[] {DeviceValue.of(List.of(DeviceValue.of(slot)))};
        assertEquals(DeviceValue.Type.ARRAY, result[0].getType());
        DeviceTable read = result[0].asList().get(0).asTable();
        assertEquals(2, read.size());
        assertEquals("minecraft:stone", read.get("name").asText());
        assertEquals(64, read.get("count").asLong());
        assertEquals(slot, read);
        assertEquals(DeviceValue.none(), read.get("damage"));

        // int・long・Long のどれで書いても、同じ整数のキーになる
        Long boxed = 3L;
        DeviceTable sparse = DeviceTable.builder().put(1, DeviceValue.of("a")).put(boxed, DeviceValue.of("c")).build();
        assertEquals("a", sparse.get(1).asText());
        assertEquals("a", sparse.get(1L).asText());
        assertEquals("c", sparse.get(3).asText());
        assertEquals("c", sparse.get(boxed).asText());
        assertEquals(DeviceValue.none(), sparse.get("1"));
        long sum = 0;
        for (DeviceValue key : sparse.keys()) {
            if (key.getType() == DeviceValue.Type.INTEGER) sum += key.asLong();
        }
        assertEquals(4, sum);

        // 対になっていないサロゲートのキーは "?" と同じ
        DeviceTable replaced = DeviceTable.builder().put("\uD800", DeviceValue.of(1)).put("?", DeviceValue.of(2)).build();
        assertEquals(1, replaced.size());
        assertEquals(2, replaced.get("\uDC00").asLong());

        assertThrows(UnsupportedOperationException.class, () -> result[0].asList().clear());
        assertThrows(NullPointerException.class, () -> DeviceValue.of(java.util.Arrays.asList(DeviceValue.of(1), null)));
        assertThrows(NullPointerException.class, () -> DeviceTable.builder().put("a", null));
    }

    @Test
    void exceptionsAndCompletionFromJava() {
        DeviceException e = new DeviceException("broken");
        assertEquals("broken", e.getMessage());
        // 作者が自分の例外を DeviceException から作れる
        class MyException extends DeviceException {
            MyException() {
                super("mine");
            }
        }
        try {
            throw new MyException();
        } catch (DeviceException caught) {
            assertEquals("mine", caught.getMessage());
        }
        DeviceCompletion completion = new DeviceCompletion() {
            private boolean done;

            @Override
            public void complete(DeviceValue... values) {
                done = true;
            }

            @Override
            public void fail(String message) {
                done = true;
            }

            @Override
            public boolean isCancelled() {
                return done;
            }
        };
        assertFalse(completion.isCancelled());
        completion.complete(DeviceValue.of(1), DeviceValue.of("x"));
        assertTrue(completion.isCancelled());
    }

    @Test
    void callContextIsAnInterface() {
        DeviceCallContext ctx = new DeviceCallContext() {
            @Override
            public String getAddress() {
                return "a";
            }

            @Override
            public String getMethod() {
                return "m";
            }

            @Override
            public boolean isMainThread() {
                return false;
            }

            @Override
            public void consumeFuel(long amount) {
            }

            @Override
            public DeviceCompletion defer() {
                throw new IllegalStateException("direct");
            }
        };
        assertFalse(ctx.isMainThread());
        assertEquals("m", ctx.getMethod());
        assertThrows(IllegalStateException.class, ctx::defer);
    }
}
