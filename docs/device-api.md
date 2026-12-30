# 他 MOD のブロックをデバイスにする（NeoForge 1.21.1）

KiBi Computers のコンピューター（ケース）は、隣の6方向のブロックに NeoForge の能力 `KibiCapabilities.DEVICE` を問い合わせ、
返った `Device` をつなぐ（#153、ADR 0153）。この文書は作者向けの説明。決めたことの根拠は `docs/adr/0153-device-capability.md`。

- 1.20.1 / Forge 版はまだない（#224）
- API の jar と Maven の公開先は未定（#17・#243）。今は MOD の jar をコンパイル時の依存にする

## 1. デバイスを書く

`pro.ikili.kibicomputers.api.device.Device` を実装する。種類（`kind`）と、メソッドの表（`DeviceMethods`）を返す。

```java
public final class ReactorDevice implements Device {
    private final ReactorBlockEntity be;
    private final DeviceMethods methods;

    public ReactorDevice(ReactorBlockEntity be) {
        this.be = be;
        this.methods = DeviceMethods.builder()
            // メインスレッドで呼ぶ（ワールドに触ってよい）。外れた後のブロックエンティティに届くことがあるので、isRemoved を見る
            .mainThread("get-heat", (ctx, args) -> {
                if (be.isRemoved()) throw new DeviceException("removed");
                return new DeviceValue[] {DeviceValue.of(be.heat())};
            })
            // プロセスのスレッドでその場で呼ぶ（ワールドに触らない・ブロックしない・メインスレッドを待たない）
            .direct("get-name", (ctx, args) -> new DeviceValue[] {DeviceValue.of("reactor")})
            .build();
    }

    @Override public String getKind() { return "mymod:reactor"; }
    @Override public DeviceMethods getMethods() { return methods; }
}
```

- `kind` は `<名前空間>:<名前>`（小文字。64 バイトまで）。**版をまたいで変えない**（保存から戻したハンドルは address と種類で引き直す）
- 時間がかかる処理は、メインスレッドのメソッドで `ctx.defer()` して、後で `complete` する。どのメソッドも短く保つ（メインスレッドの呼び出しは、
  1台あたり 1 tick に件数の上限があり、サーバー全体の予算もある）。後からワールドを変えるなら、6 節の取り消しの扱いを守る
- `onAttached`・`onDetached` は、メインスレッドで、デバイスの表の書き込みのロックの中で呼ばれる。ブロックしたり重い処理をしたりしない

### 一覧と表を返す

値（`DeviceValue`）は、配列（`DeviceValue.of(List)`）と表（`DeviceTable`）を持てる。在庫のような一覧は 1 回の呼び出しで返す。1 件ずつのメソッドに分けると、
メインスレッドの呼び出しが件数の分だけ要り、途中で中身が変わって食い違う。

```java
.mainThread("list-items", (ctx, args) -> {
    List<DeviceValue> slots = new ArrayList<>();
    for (int i = 0; i < inventory.getSlots(); i++) {
        ItemStack stack = inventory.getStackInSlot(i);
        if (stack.isEmpty()) continue;
        slots.add(DeviceValue.of(DeviceTable.builder()
            .put("slot", DeviceValue.of(i + 1))
            .put("name", DeviceValue.of(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString()))
            .put("count", DeviceValue.of(stack.getCount()))
            .build()));
    }
    return new DeviceValue[] {DeviceValue.of(slots)};
})
```

- **項目の多い結果は、最初から表で返す。** 後から項目を足すときは、表のキーを足すだけにする（順番・意味・型は変えない）。受け手は知らないキーを無視する約束
- **1 回の上限**（引数と結果のそれぞれ。仮の値）: 1,024 個、入れ子 8 段、文字列とバイト列の合計 64 KiB。配列・表そのものと、表のキーも 1 個に数える。
  上の例の表（`slot`・`name`・`count`）は 1 件 7 個（表 1・キー 3・値 3）なので、54 スロットなら一覧の配列を入れて 379 個、1 回に返せるのは 146 件まで。結果が超えると、呼ぶ側には `failed` が届く
- **上限を超えうる一覧はページに分ける。** 始める位置を引数で受け、続きの位置を結果に足す（例: `list-items(from)` が `[一覧, 次の位置]` を返し、終わりなら次の位置を返さない）
- 一覧の中に `DeviceValue.none()` を入れない（Lua では穴になり、`#` が決まらない）。表では、値がないキーを省く。受け手には「値が `none`」と「キーがない」は同じに見える
- キーが整数の 1〜n の表は、n 個の配列と同じ値。引数で表を受けるときは `args.getTable(i)` を使う（配列も受ける）。配列だけを受けるなら `args.getList(i)`
- `DeviceTable` のキーは文字列か整数。整数の `1` と文字列の `"1"` は別のキー。対になっていないサロゲートを含むキーは `?` にそろう
- イベント（`DeviceContext.postEvent`）の値にも配列と表を載せられる。上限は 32 個・4 KiB と小さいので、大きな中身は載せず、イベントで知らせてメソッドで取らせる

## 2. 能力を登録する

MOD のイベントバスの `RegisterCapabilitiesEvent` で登録する。KiBi Computers が入っていないときに `KibiCapabilities` を読むと
`NoClassDefFoundError` になるので、**KiBi に触るクラスは `ModList.get().isLoaded("kibicomputers")` のときだけ読み込む**。

```java
// MyMod のコンストラクター
if (ModList.get().isLoaded("kibicomputers")) KibiCompat.register(modEventBus);

// KibiCompat.java（KiBi が入っているときだけ読み込まれる）
public final class KibiCompat {
    public static void register(IEventBus modBus) {
        modBus.addListener(RegisterCapabilitiesEvent.class, event ->
            event.registerBlockEntity(KibiCapabilities.DEVICE, MyBlockEntities.REACTOR.get(), (be, side) -> be.kibiDevice()));
    }
}

// ReactorBlockEntity: 同じ実体をキャッシュして返す
private ReactorDevice device;
public ReactorDevice kibiDevice() {
    if (device == null) device = new ReactorDevice(this);
    return device;
}
```

- 文脈の `Direction` は、問い合わせたブロックの、ケースを向いた面。`null` は「面を問わない」。面で選ぶのは「出す・出さない」だけにする。出さない面の隣のケースは、同じ位置のデバイスを、ほかの面のケースが出していても、つながない
- 問い合わせはサーバーでだけ行われる

## 3. 返すものの規則

- **同じブロックには、同じ実体をキャッシュして返す。** KiBi は実体の同一性（`==`）で比べる。同じ実体なら、能力が無効化されてもつなぎ直さない。
  問い合わせのたびに新しい実体を返すと、無効化のたびに外してつなぎ直す（ゲストには `device-detached`・`device-attached` が届く）
- **出すものが変わったら `level.invalidateCapabilities(pos)` を呼ぶ**（ブロックエンティティなら `invalidateCapabilities()`）。
  ブロックエンティティの置く・壊す・読み込み・アンロードは NeoForge が知らせる。普通のブロック（ブロックエンティティなし）の置く・壊す・状態の変化は、
  `onPlace`・`onRemove` などで作者が呼ぶ
- メソッドの表を変えたいときは、新しい実体を返して無効化する。KiBi は前の実体を外し（`onDetached`）、新しい実体をつなぐ（`onAttached`）。
  address と種類が同じなら、ゲストのハンドルはそのまま使える
- ブロックエンティティの `setRemoved`・`clearRemoved` を上書きするときは、`super` を呼ぶ（NeoForge の無効化がそこから出る）

## 4. つながりの規則

- **同じ実体がつながるマシンは1台だけ。** 隣のケースは、つないでいるケースが手放す（電源を切る・壊れる・アンロードする）までつながない
- `onAttached` は、前の `onDetached` の後にしか呼ばれない（交互に並ぶ）
- マルチブロックの各部から同じ実体を返してよい。1台のケースが複数の部分に触れても、つなぐのは1回（下・上・北・南・西・東の順で最初の部分から）
- address（小文字の UUID）は、つないだブロックのもの。ブロックエンティティがあれば、KiBi がそのデータ添付 `kibicomputers:device_address` に書く
  （ブロックエンティティの NBT の `neoforge:attachments` に入る）。ブロックエンティティがなければ、ディメンションと座標から決まる（保存しない）
- 複数のマシンでの共有は、今は約束も否定もしない（#726）
- 1台のマシンにつなげる数には上限がある（CPU で決まる）。満杯なら、空くまでつながない

## 5. 例外

- provider・`kind`・`methods`・`onAttached`・`onDetached` が投げた例外は、KiBi が受けてログに出す（サーバーは止めない）
- **つなぐときに例外を投げたデバイスは、そのケースでは、新しい実体を返して無効化する・ブロックを置き直す・電源を入れ直すまで試さない**
- provider が投げた面はデバイスなしとみなす。次に試すのは、ほかの理由のつなぎ直しか、電源の入れ直し
- 能力が消えた（壊した・無効化して `null` を返した）後、マシンから外れるまでの呼び出しは `failed("device unavailable")` になる
- メソッドの中で `DeviceException` を投げると、ゲストには `failed(message)` が届く。ほかの例外は `failed("internal error")`

## 6. ワールドを変えるメソッド

クラッシュのあとなどにコンピューターが前の保存に戻ると、ワールドはそのままで、プログラムだけが前の状態になる。そのため、同じ呼び出しがもう一度来ることがある。(a) 保存の時点でまだ始まっていなかった呼び出しを KiBi が積み直す場合と、(b) 保存の後に出した呼び出しを、プログラムがもう一度出す場合がある。

- **値を設定する形を勧める**（「向きを北にする」「出力を 7 にする」）。何度呼んでも同じ結果になる。「反転する」「1 増やす」の形にしない
- **取り消された呼び出し（呼ぶ側に `interrupted` を返すものを含む）は、その後ワールドを変えない。** コンピューターを止めた・待っていたプロセスが終わったなどで呼び出しが要らなくなっても、KiBi は `DeviceCompletion.isCancelled` を立てて呼び出しを終えるだけで、`ctx.defer()` した作者の処理は止まらない。後の tick で変えるメソッドは、変える tick ごとにメインスレッドで `isCancelled` を見て、`true` なら何も変えずにやめる。守らないと、呼ぶ側が `interrupted` を受け取った後にワールドが変わり、下の番号を読んでも実行したかどうかを決められない
- 繰り返すと変わるメソッド（移動・搬送・クラフトなど）は、作者が自分のブロックの NBT に通し番号を持つ
  - ワールドを変えるたびに 1 増やし、変えたのと同じ tick に書く（`setChanged()`）
  - 数 tick かかる操作は、呼び出しを受けた tick ではなく、ワールドを変える tick で番号を照合して増やす
  - 呼ぶ側には、最後に見た番号を引数で渡してもらう。今の番号を読むメソッドも出す
  - 合わなければ何も変えず、「ずれた」と今の番号を**結果の値**で返す（`DeviceException` にしない）。成功は新しい番号を返す。普通の失敗では番号を進めない
  - 他 MOD のデバイスは、つながるマシンが 1 台なので、この規則をそのまま使える
- 守れるのは、番号と一緒に保存されるものだけ。変える相手が別のチャンクにあり、片方だけが保存されて落ちたときの食い違いは防げない
- KiBi の照合の部品は、まだ他 MOD には公開していない。効果の種類（もう一度実行してよいか）の宣言は #1294 で入る
