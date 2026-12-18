package mindustry.ui.fragments;

import arc.*;
import arc.Input.*;
import arc.func.*;
import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.math.*;
import arc.scene.*;
import arc.scene.event.*;
import arc.scene.ui.*;
import arc.scene.ui.Label.*;
import arc.scene.ui.TextField.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import arc.util.Timer;
import mindustry.*;
import arc.input.*;
import mindustry.client.*;
import mindustry.client.fallen.ChatTranslator;
import mindustry.client.ui.*;
import mindustry.client.utils.*;
import mindustry.core.*;
import mindustry.game.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.input.*;
import mindustry.ui.*;

import java.util.*;

import static arc.Core.*;
import static mindustry.Vars.*;

public class ChatFragment extends Table{
    private static int messagesShown = 10;
    private static final ImageButton.ImageButtonStyle uploadStyle = new ImageButton.ImageButtonStyle(Styles.emptyi);
    public Seq<ChatMessage> messages = new Seq<>();
    /** Уведомления (гриф, смерти юнитов, узлы...), рисуются отдельной панелью над чатом при включенной настройке alertchat */
    public Seq<ChatMessage> alerts = new Seq<>();
    private static final int alertsShown = 6;
    private static final float alertLifetime = 15f, alertFade = 2f; // секунды
    private int alertScroll = 0;
    private float alertsBottom = Float.MAX_VALUE;
    private float fadetime;
    private boolean shown = false;
    public TextField chatfield;
    private Label fieldlabel = new Label(">");
    private ChatMode mode = ChatMode.normal;
    private Font font;
    private GlyphLayout layout = new GlyphLayout();
    private float offsetx = Scl.scl(4), offsety = Scl.scl(4), fontoffsetx = Scl.scl(2), chatspace = Scl.scl(50);
    private Color shadowColor = new Color(0, 0, 0, 0.5f);
    private float textspacing = Scl.scl(10);
    private Seq<String> history = new Seq<>();
    private int historyPos = 0;
    private int scrollPos = 0;
    private boolean lastFrameHadFocus;
    /** Последнее применённое состояние настроек forcestripcolor* */
    private int colorStripMode;

    public Seq<Autocompleteable> completion = new Seq<>(); // FINISHME: The autocompletion system is awful.
    private int completionPos = -1;
    private static final Color hoverColor = Color.sky.cpy().mul(0.5f);

    public ChatFragment(){
        super();
        setShownMessages();

        setFillParent(true);
        font = Fonts.def;

        visible(() -> {
            if (state.isMenu() && messages.size > 0) {
                if (shown) hide(false);
                clearMessages();
            }
            return ui.hudfrag.shown();
        });

        update(() -> {
            int stripMode = stripMode();
            if(stripMode != colorStripMode){
                colorStripMode = stripMode;
                restripe();
            }

            boolean hasOtherFocus = (scene.getKeyboardFocus() != null && !chatfield.hasKeyboard()) && !(ui.minimapfrag.shown() && !(scene.getKeyboardFocus() instanceof TextField));

            if(input.keyTap(Binding.chat) && !hasOtherFocus && !lastFrameHadFocus && !ui.consolefrag.shown()){
                toggle();
            }

            if(shown){
                if(input.keyTap(Binding.chatHistoryPrev) && historyPos < history.size - 1){
                    if(historyPos == 0) history.set(0, chatfield.getText().replaceFirst("^" + mode.normalizedPrefix(), ""));
                    historyPos++;
                    updateChat();
                }
                if(input.keyTap(Binding.chatHistoryNext) && historyPos > 0){
                    historyPos--;
                    updateChat();
                }
                boolean tabConsumed = false;
                // GL: with only the mode prefix typed ("!c "), Tab always switches the mode instead of completing a command
                boolean onlyPrefix = chatfield.getText().equals(mode.normalizedPrefix());
                if (input.keyTap(Binding.chatAutocomplete) && completion.any() && !onlyPrefix /*&& mode == ChatMode.normal*/) {
                    completionPos = Mathf.clamp(completionPos, 0, completion.size - 1);
                    String oldText = chatfield.getText();
                    String newText = completion.get(completionPos).getCompletion(chatfield.getText());
                    if(!(newText.equals(oldText) || oldText.equals(newText + " "))){
                        //sometimes the autocomplete returns that it has a value
                        //but it doesn't actually do anything
                        //this breaks tab to switch modes
                        chatfield.setText(newText + " ");
                        updateCursor();
                        tabConsumed = true;
                    }
                }
                if (input.keyTap(Binding.chatMode) && !tabConsumed) {
                    nextMode();
                }
                float scroll = input.axis(Binding.chatScroll);
                if(alertChat() && input.mouseY() > alertsBottom){
                    alertScroll = (int)Mathf.clamp(alertScroll + scroll, 0, Math.max(0, alerts.size - alertsShown));
                }else{
                    scrollPos = (int)Mathf.clamp(scrollPos + scroll, 0, Math.max(0, messages.size - messagesShown));
                }
            }

            lastFrameHadFocus = hasOtherFocus;
        });

        history.insert(0, "");
        setup();
    }

    public static void setShownMessages(){
        messagesShown = Core.settings.getInt("shownmessagescount");
    }

    // FINISHME: Awful.
    void updateCompletion() {
        if (Autocomplete.matches(chatfield.getText())) {
            Seq<Autocompleteable> oldCompletion = completion;
            completion = Autocomplete.closest(chatfield.getText()).retainAll(item -> item.matches(chatfield.getText()) > 0.5f);
            if (completion.size > 4) completion.removeRange(0, completion.size - 5);
            if (!Arrays.equals(completion.items, oldCompletion.items)) {
                completionPos = completion.size - 1;
            }
        } else {
            completion.clear();
        }
    }

    public void build(Group parent){
        scene.add(this);
    }

    public void clearMessages(){
        if(!settings.getBool("clearchatonleave")) return;
        messages.clear();
        alerts.clear();
        alertScroll = 0;
        history.clear();
        history.insert(0, "");
    }

    private void setup(){
        uploadStyle.imageCheckedColor = Pal.accent;

        fieldlabel.setStyle(new LabelStyle(fieldlabel.getStyle()));
        fieldlabel.getStyle().font = font;
        fieldlabel.setStyle(fieldlabel.getStyle());

        chatfield = new TextField("", new TextFieldStyle(scene.getStyle(TextFieldStyle.class))) {
            // Another scuffed way to allow pasting long js
            {
                layout.ignoreMarkup = false;
            }
            @Override
            public void paste(String content, boolean fireChangeEvent) {
                if (content != null && (content.startsWith("!js ") || content.startsWith("!kt ")) &&
                    Math.min(hasSelection ? selectionStart : Integer.MAX_VALUE, cursor) == 0) // Only increase length if pasting into front of text
                        chatfield.setMaxLength(0);
                super.paste(content, fireChangeEvent);
            }
        };

        // Ctrl+V без текста в буфере — пробуем прикрепить картинку к сообщению
        chatfield.addListener(new InputListener(){
            @Override
            public boolean keyDown(InputEvent event, KeyCode keycode){
                if(keycode == KeyCode.v && Core.input.ctrl()){
                    String text = Core.app.getClipboardText();
                    if((text == null || text.isEmpty()) && UploadDialog.INSTANCE.pasteImageFromClipboard()){
                        ui.showInfoToast("Image attached (" + UploadDialog.INSTANCE.imageCount() + ")", 2f);
                    }
                }
                return false;
            }
        });

        chatfield.updateVisibility();
        chatfield.setFocusTraversal(false);
        chatfield.setProgrammaticChangeEvents(true);
        chatfield.setFilter((f, c) -> c != '\t'); // Using .changed(...) and allowing tabs causes problems for tab completion and cursor position, .typed(...) doesn't do what I need
        chatfield.changed(() -> {
            updateMaxLength();

            // FINISHME: Implement proper replacement & string interpolation system
            var replacement = switch (chatfield.getText().replaceFirst("^" + mode.normalizedPrefix(), "")) {
                case "!r " -> "!e " + ClientVars.lastCertName + " ";
                case "!b " -> "!builder ";
                case "!cu ", "!cr " -> "!cursor ";
                case "!u " -> "!unit ";
                case "!!" -> "! !";
                case "!h " -> "!here ";
                default -> null;
            };
            if (replacement != null) {
                app.post(() -> { // .changed(...) is called in the middle of the typed char being processed, workaround is to update cursor on the next frame
                    chatfield.setText((chatfield.getText().startsWith(mode.normalizedPrefix()) ? mode.normalizedPrefix() : "") + replacement);
                    updateCursor();
                });
            }

            updateCompletion();
        });
        chatfield.setMaxLength(Vars.maxTextLength);
        chatfield.getStyle().background = null;
        chatfield.getStyle().fontColor = Color.white;
        chatfield.setStyle(chatfield.getStyle());
        chatfield.setOnlyFontChars(false);

        bottom().left().marginBottom(offsety).marginLeft(offsetx * 2);
        button(Icon.uploadSmall, uploadStyle, UploadDialog.INSTANCE::show).padRight(5f).tooltip("@client.uploadimages").visible(() -> shown).checked(h -> UploadDialog.INSTANCE.hasImage());
        // FD's addition: chat translation, incoming and outgoing (tap: language and on/off, right click: on/off)
        for(boolean in : new boolean[]{true, false}){
            TextButton tb = button("", Styles.nonet, () -> ChatTranslator.showPicker(in)).padRight(5f).height(28f).padBottom(offsety)
                .tooltip(in ? "@client.chattrans.in" : "@client.chattrans.out").visible(() -> shown).get();
            tb.getLabel().setText(() -> ChatTranslator.label(in));
            tb.clicked(arc.input.KeyCode.mouseRight, () -> {
                if(in) ChatTranslator.toggleIn();
                else ChatTranslator.toggleOut();
            });
        }
        add(fieldlabel).padBottom(6f);
        chatfield.typed(this::handleType);

        bottom().left().marginBottom(offsety).marginLeft(offsetx * 2).add(fieldlabel).padBottom(6f);

        add(chatfield).padBottom(offsety).padLeft(offsetx).growX().padRight(offsetx).height(28);

        if(Vars.mobile){
            marginBottom(105f);
            marginRight(240f);
        }
    }

    //no mobile support.
    private void handleType(char c){
        int cursor = chatfield.getCursorPosition();
        if(c == ':'){
            int index = chatfield.getText().lastIndexOf(':', cursor - 2);
            if(index >= 0 && index < cursor){
                String text = chatfield.getText().substring(index + 1, cursor - 1);
                String uni = Fonts.getUnicodeStr(text);
                if((uni == null || uni.isEmpty()) && Iconc.codes.containsKey(text)) uni = Character.toString((char)Iconc.codes.get(text));
                if(uni != null && !uni.isEmpty()){
                    chatfield.setText(chatfield.getText().substring(0, index) + uni + chatfield.getText().substring(cursor));
                    chatfield.setCursorPosition(index + uni.length());
                }
            }
        }
    }

    /** Updates the max length of the message based on command and server status */
    private void updateMaxLength() {
        updateMaxLength(chatfield.getText());
    }

    private void updateMaxLength(String text) {
        int max = maxTextLength;
        if (Server.io.b()) max = 256; // io allows longer messages FINISHME: Add this to fooplugin as an optional feature with a length specified by packet? Would require server to run a custom jar or provide their own mixin
        max -= 2; // Account for 2 char message id
        if (text.startsWith("!js ") || text.startsWith("!kt ")) max = 0; // If running js or kt, allow infinite length
        if (text.startsWith("!c ")) max = 503; // Max foo's chat length is 1000
        chatfield.setMaxLength(max);
    }

    protected void rect(float x, float y, float w, float h){
        //prevents texture bindings; the string lookup is irrelevant as it is only called <10 times per frame, and maps are very fast anyway
        Draw.rect("whiteui", x + w/2f, y + h/2f, w, h);
    }

    public ClickableArea hoveredButton = null;

    @Override
    public void draw(){
        boolean forceChat = Core.settings.getBool("forcechat");
        float opacity = Core.settings.getInt("chatopacity") / 100f;
        float textWidth = Math.min(Core.graphics.getWidth()/1.5f, Scl.scl(700f));

        Draw.color(shadowColor);

        if(shown){
            rect(offsetx, chatfield.y + scene.marginBottom, chatfield.getWidth() + 15f, chatfield.getHeight() - 1);
        }

        super.draw();

        float spacing = chatspace;

        chatfield.visible = shown;
        fieldlabel.visible = shown;

        Draw.color(shadowColor, shadowColor.a * opacity);

        hoveredButton = null;
        float theight = offsety + spacing + getMarginBottom() + scene.marginBottom;
        theight = drawMessages(messages, scrollPos, messagesShown, theight, textWidth, opacity, (i, msg) -> shown || forceChat ? 1f : Mathf.clamp(fadetime - i, 0f, 1f));

        if(alertChat()){
            alertsBottom = theight;
            drawMessages(alerts, alertScroll, alertsShown, theight + textspacing * 2, textWidth, opacity, (i, msg) -> shown ? 1f :
                Mathf.clamp((alertLifetime - Time.timeSinceMillis(msg.alertAt) / 1000f) / alertFade, 0f, 1f));
        }else{
            alertsBottom = Float.MAX_VALUE;
        }

        if(fadetime > 0 && !shown){
            fadetime -= Time.delta / 180f;
        }

        if (completion.any() && shown) {
            float pos = Reflect.<FloatSeq>get(TextField.class, chatfield, "glyphPositions").peek() + chatfield.x;
            StringBuilder contents = new StringBuilder();
            int index = 0;
            for (Autocompleteable auto : completion) {
                String completion = auto.getHover(chatfield.getText());
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < Math.min(completion.length(), chatfield.getText().length()); i++) {
                    if (completion.charAt(i) == chatfield.getText().charAt(i)) {
                        sb.append(completion.charAt(i));
                    } else {
                        break;
                    }
                }
                String ending = completion.substring(sb.length());
                if (index == completionPos) {
                    contents.append("[#a9d8ff]");
                }
                contents.append(ending);
                contents.append("[]\n");
                index++;
            }
            font.getCache().clear();
//            float height = font.getCache().getLayouts().sumf(item -> item.height);
            float height = font.getData().lineHeight * completion.size;
//            System.out.println(height);
            font.getCache().addText(contents.toString(), pos, 10f + height);
            Draw.color(shadowColor);
            Fill.crect(pos, 10f + font.getData().lineHeight, font.getCache().getLayouts().max(item -> item.width).width, height - font.getData().lineHeight);
            Draw.color();
            font.getCache().draw();
        }
        Draw.color();
    }

    private interface MessageAlpha{
        float get(int index, ChatMessage msg);
    }

    /** Рисует сообщения list[from, from + count) снизу вверх начиная с высоты theight, возвращает высоту верхнего края. */
    private float drawMessages(Seq<ChatMessage> list, int from, int count, float theight, float textWidth, float opacity, MessageAlpha alphaf){
        boolean first = true;
        for(int i = from; i < list.size && i < count + from; i++){
            ChatMessage msg = list.get(i);
            float alpha = alphaf.get(i, msg);
            if(alpha <= 0f) continue;

            layout.setText(font, msg.formattedMessage, Color.white, textWidth, Align.bottomLeft, true);
            theight += layout.height + textspacing;
            if(first) theight -= textspacing + 1;
            first = false;

            font.getCache().clear();
            font.getCache().setColor(Color.white);
            font.getCache().addText(msg.formattedMessage, fontoffsetx + offsetx, offsety + theight, textWidth, Align.bottomLeft, true);

            Color color = msg.backgroundColor;
            if (color == null) {
                color = shadowColor;
                color.a = shadowColor.a;
            } else {
                color.a = .8f;
            }

            if(alpha < 1f){
                font.getCache().setAlphas(alpha * opacity);
                Draw.color(color.r, color.g, color.b, shadowColor.a * alpha * opacity);
            }else{
                font.getCache().setAlphas(opacity);
                Draw.color(color);
            }

            rect(offsetx, theight - layout.height - 2, textWidth + Scl.scl(4f), layout.height + textspacing);

            msg.start = theight - layout.height - 2;
            msg.height = layout.height + textspacing;
            float mouseX = input.mouseX(), mouseY = input.mouseY();

            if (mouseY > msg.start && mouseY < msg.start + msg.height && mouseX < offsetx + textWidth + Scl.scl(4f) && msg.buttons != null && !msg.buttons.isEmpty()) {
                if (font.getCache().getLayouts().size != 1) throw new RuntimeException("Wrong layouts: " + font.getCache().getLayouts()); // This should only ever be 1. If It's not something is very wrong.
                int idx = 0;

                findButton:
                for (var r : font.getCache().getLayouts().get(0).runs) { // Find hovered button
                    if (r.continuation) idx++; // Line wrap before this, add offset
                    float lineY = r.y + theight - font.getLineHeight() + 2;
                    float x = r.x + r.xAdvances.get(0) + fontoffsetx + offsetx;
                    for (int c = 0; c < r.glyphs.size; c++) {
                        idx++;
                        if (((char)r.glyphs.get(c).id) == '[') { // When we reach "[" we need to skip anything that would be considered a color code.
                            StringBuilder remainingGlyphs = new StringBuilder(r.glyphs.size - c - 1);
                            for (int ch = c + 1; ch < r.glyphs.size; ch++) remainingGlyphs.append((char)r.glyphs.get(ch).id);
                            idx -= Strings.parseColorMarkupPublic(remainingGlyphs.toString(), 0, remainingGlyphs.length());
                        }
                        float w = r.xAdvances.get(c + 1);

                        if (mouseX > x && mouseX <= x + w && mouseY > lineY && mouseY < lineY + font.getLineHeight()) { // The mouse is within this character
                            for (var area : msg.buttons) {
                                if (idx > area.start && idx <= area.end) { // The character is within the button ranges.
                                    hoveredButton = area;

                                    if (Core.input.keyTap(Binding.select)) area.clicked.run();
                                    if (control.input instanceof DesktopInput) Core.graphics.cursor(Graphics.Cursor.SystemCursor.hand);
                                    break findButton;
                                }
                            }
                        }
                        x += w;
                    }
                }

                highlightButton:
                if (hoveredButton != null) { // Highlight hovered button...
                    Draw.color(hoverColor);
                    idx = 0;
                    for (var r : font.getCache().getLayouts().get(0).runs) {
                        if (r.continuation) idx++; // Skip on newline
                        float lineY = r.y + theight - font.getLineHeight() + 2;
                        float x = r.x + r.xAdvances.get(0) + fontoffsetx + offsetx;
                        for (int c = 0; c < r.glyphs.size; c++) {
                            idx++;
                            if (((char)r.glyphs.get(c).id) == '[') { // When we reach "[" we need to skip anything that would be considered a color code.
                                StringBuilder remainingGlyphs = new StringBuilder(r.glyphs.size - c - 1);
                                for (int ch = c + 1; ch < r.glyphs.size; ch++) remainingGlyphs.append((char)r.glyphs.get(ch).id);
                                idx -= Strings.parseColorMarkupPublic(remainingGlyphs.toString(), 0, remainingGlyphs.length());
                            }
                            float w = r.xAdvances.get(c + 1);
                            if (idx > hoveredButton.start && idx <= hoveredButton.end) rect(x, lineY, w, font.getLineHeight()); // Highlight this character
                            x += w;
                            if (idx > hoveredButton.end - 1) break highlightButton; // We are done highlighting this button
                        }
                    }
                }
            }
            Draw.color(shadowColor, shadowColor.a * opacity);

            font.getCache().draw();

            if (msg.attachments != null && msg.attachments.any()) {
                Draw.color();
                if (!shown) Draw.alpha(alpha * opacity);
                float x = textWidth - 10f;
                float y = offsety + theight - layout.height;
                Icon.imageSmall.draw(x, y, layout.height, layout.height);
                Tmp.r3.set(x, y, layout.height, layout.height);
                if (Tmp.r3.contains(input.mouse()) && input.keyTap(Binding.select)) {
                    new AttachmentDialog(msg.unformatted, msg.attachments);
                }
            }
        }
        return theight;
    }

    //ping format: "x,y [text]"
    public static void checkPing(String message){
        if (message.startsWith("/") || message.startsWith(ClientVars.clientCommandHandler.prefix)) return;
        var coords = NetClient.findCoords(message, true);
        if (coords.size == 0) return;
        var msg = new StringBuilder(message);
        for (int i = coords.size - 1; i >= 0; i--) {
            var c = coords.get(i);
            msg.delete(c.start, c.end);
            if (c.start > 0 && msg.length() > c.start && msg.charAt(c.start-1) == ' ' && msg.charAt(c.start) == ' ') msg.deleteCharAt(c.start); // Coords in the middle with a space on either side: delete one of the spaces
            if (msg.length() > 0 && msg.charAt(0) == ' ') msg.deleteCharAt(0); // Make sure the message doesn't start with a space (coords were right at the start)
            if (msg.length() > 0 && msg.charAt(msg.length() - 1) == ' ') msg.deleteCharAt(msg.length() - 1); // Make sure the message doesn't end with a space (coords were right at the end)
        }
        var c = coords.first().pos;
        Call.pingLocation(player, c.x, c.y, msg.toString());
    }

    private void sendMessage(){
        String message = chatfield.getText().trim();
        clearChatInput();

        //avoid sending prefix-empty messages
        if(message.isEmpty() || (message.startsWith(mode.prefix) && message.substring(mode.prefix.length()).isEmpty())) return;

        if(history.size < 2 || !history.get(1).equals(message)) history.insert(1, message.replaceFirst("^" + mode.normalizedPrefix(), ""));

        // Allow sending commands with chat modes; "/t /help" becomes "/help", "/a !go" becomes "!go"
        for (ChatMode mode : ChatMode.all) {
            message = message.replaceFirst("^" + mode.prefix + " ([/!])", "$1");
        }

        StringBuilder messageBuild = new StringBuilder(message);

        for (var entry : ClientVars.containsCommandHandler.entries()){ // s l o w
            var prefix = entry.key.toString();
            int pos = -1;
            while (true) {
                pos = messageBuild.indexOf(prefix, pos + 1);
                if(pos == -1 || pos == messageBuild.length() - 1) break;
                String tmp = messageBuild.substring(pos + 1);
                if(tmp.startsWith(prefix)){ // double prefix - escaped
                    messageBuild.deleteCharAt(pos);
                    continue;
                }
                for(var pair : entry.value){
                    String cmd = pair.getFirst();
                    if(tmp.startsWith(cmd)){
                        String replace = pair.getSecond().get();
                        messageBuild.replace(pos, pos + cmd.length() + 1, replace);
                        pos += replace.length() - 1;
                        break;
                    }
                }
            }
        }
        message = messageBuild.toString();

        // FD's addition: the outgoing translation, only the text (not the chat mode prefix, not commands)
        if(ChatTranslator.outEnabled() && !UploadDialog.INSTANCE.hasImage()){
            String modePrefix = "";
            for(ChatMode m : ChatMode.all){
                if(!m.prefix.isEmpty() && message.startsWith(m.prefix + " ")){
                    modePrefix = m.prefix + " ";
                    break;
                }
            }
            String body = message.substring(modePrefix.length());
            String clean = body.startsWith("/") || body.startsWith("!") ? null : ChatTranslator.cleanForTranslation(body);
            if(clean != null && !ChatTranslator.alreadyInTarget(clean, ChatTranslator.outLang())){
                String p = modePrefix;
                ChatTranslator.translateOutgoing(Strings.stripColors(body), translated -> finishSend(p + translated));
                return;
            }
        }

        finishSend(message);
    }

    private void finishSend(String message){
        checkPing(message);

        int chatMode = Core.settings.getInt("uchatmode", 0);
        boolean isCommand = message.startsWith("/") || message.startsWith("!");

        if (chatMode > 0 && mode == ChatMode.normal && !isCommand) {
            message = applyChatStyle(message, chatMode);
            if (chatMode == 2) {
                randomizeGradientColors();
            }
        }

        if (message.length() > chatPacketLimit() || (chatMode > 0 && !isCommand)) {
            sendSmartMessage(message);
        } else {
            handleClientCommand(message);
        }
    }

    // FD's addition: new random gradient colors before every message
    public static void randomizeGradientColors() {
        int rndMode = Core.settings.getInt("uchatgradientrnd", 0);
        if (rndMode == 0) return;

        Color c1 = new Color();
        Color c2 = new Color();

        if (rndMode == 1) {
            // 1. Полный рандом (любые оттенки и яркость)
            c1.set(Mathf.random(), Mathf.random(), Mathf.random(), 1f);
            c2.set(Mathf.random(), Mathf.random(), Mathf.random(), 1f);

        } else if (rndMode == 2) {
            // 2. Только яркие (но цвета между собой не согласованы)
            c1.fromHsv(Mathf.random(360f), Mathf.random(0.75f, 1f), Mathf.random(0.85f, 1f));
            c2.fromHsv(Mathf.random(360f), Mathf.random(0.75f, 1f), Mathf.random(0.85f, 1f));

        } else if (rndMode == 3) {
            // 3. Гармоничные градиенты (Цветовая теория: Analogous / Split-Complementary)
            float baseHue = Mathf.random(360f);

            // Сдвиг оттенка: выбираем либо плавный переход (50-80°), либо неоновый закатный (100-135°)
            float hueShift = Mathf.randomBoolean() ? Mathf.random(50f, 85f) : Mathf.random(105f, 135f);

            // Случайное направление по цветовому кругу (по часовой или против)
            if (Mathf.randomBoolean()) hueShift = -hueShift;

            float endHue = (baseHue + hueShift + 360f) % 360f;

            // Насыщенность и яркость держим в «сочном» диапазоне
            float sat1 = Mathf.random(0.8f, 1f);
            float sat2 = Mathf.random(0.75f, 0.95f);
            float val1 = Mathf.random(0.9f, 1f);
            float val2 = Mathf.random(0.9f, 1f);

            c1.fromHsv(baseHue, sat1, val1);
            c2.fromHsv(endHue, sat2, val2);
        }

        Core.settings.put("uchatgradientstart", c1.toString().substring(0, 6));
        Core.settings.put("uchatgradientend", c2.toString().substring(0, 6));
    }

    // GL: colored chat taken from Morj's client: fewer color tags (no tags on spaces or repeated colors),
    // automatic step, word based splitting that carries the color, packet limit taken from the server limit.
    /** Leave room for Foo's invisible message-id from {@code Main.sign}. */
    static int chatPacketLimit(){
        return Math.max(80, maxTextLength - 16);
    }

    static String hexRgb(Color c){
        int r = Mathf.clamp((int)(c.r * 255f + 0.5f), 0, 255);
        int g = Mathf.clamp((int)(c.g * 255f + 0.5f), 0, 255);
        int b = Mathf.clamp((int)(c.b * 255f + 0.5f), 0, 255);
        return String.format("%02x%02x%02x", r, g, b);
    }

    static Color colorFromSetting(String key, String def, Color out){
        String u = Core.settings.getString(key, def);
        if(u == null || u.isBlank()) u = def;
        u = u.trim();
        if(u.startsWith("#")) u = u.substring(1);
        Color named = Colors.get(u);
        if(named != null){
            out.set(named);
            out.a = 1f;
            return out;
        }
        try{
            out.set(Color.valueOf(u));
        }catch(Exception e){
            try{
                out.set(Color.valueOf(def));
            }catch(Exception ignored){
                out.set(Pal.accent);
            }
        }
        out.a = 1f;
        return out;
    }

    private String applyChatStyle(String msg, int mode){
        String raw = Strings.stripColors(msg);
        if(raw.isEmpty()) return msg;

        if(mode == 1){
            Color c = colorFromSetting("uchatcolor", "ffd37f", Tmp.c1);
            return "[#" + hexRgb(c) + "]" + raw;
        }

        int totalLen = raw.length();
        int step = totalLen > 60 ? 3 : (totalLen > 20 ? 2 : 1);
        StringBuilder res = new StringBuilder(totalLen * 8);
        String lastHex = "";

        Color start = Tmp.c2, end = Tmp.c3;
        if(mode == 2){
            colorFromSetting("uchatgradientstart", "ffd37f", start);
            colorFromSetting("uchatgradientend", "ffffff", end);
        }

        for(int i = 0; i < totalLen; i++){
            char ch = raw.charAt(i);
            if(ch != ' ' && !Character.isWhitespace(ch) && i % step == 0){
                float progress = totalLen <= 1 ? 0f : (float)i / (totalLen - 1);
                String hex;
                if(mode == 2){
                    hex = hexRgb(Tmp.c1.set(start).lerp(end, progress));
                }else if(mode == 3){
                    hex = hexRgb(Tmp.c1.fromHsv(progress * 360f, 0.85f, 1f).a(1f));
                }else if(mode == 4){
                    int s = Mathf.clamp((int)(progress * 9f), 0, 9);
                    hex = "f" + s + s + "000";
                }else{
                    hex = null;
                }
                if(hex != null && !hex.equals(lastHex)){
                    res.append("[#").append(hex).append(']');
                    lastHex = hex;
                }
            }
            res.append(ch);
        }
        return res.toString();
    }

    private void sendSmartMessage(String styled){
        int limit = chatPacketLimit();
        Seq<String> chunks = splitChatByWords(styled, limit);
        if(chunks.isEmpty()){
            if(styled.length() <= limit) handleClientCommand(styled);
            return;
        }
        for(int i = 0; i < chunks.size; i++){
            String toSend = chunks.get(i);
            float delay = i * 1.1f;
            if(i == 0) handleClientCommand(toSend);
            else arc.util.Timer.schedule(() -> handleClientCommand(toSend), delay);
        }
    }

    /** GL: send a generated message (panel reports) with the same chat color style and splitting as typed messages. */
    public void sendStyled(String message, boolean team){
        if(message == null || message.isEmpty()) return;
        int chatMode = Core.settings.getInt("uchatmode", 0);
        if(chatMode > 0) message = applyChatStyle(message, chatMode);
        String prefix = team ? "/t " : "";
        Seq<String> chunks = splitChatByWords(message, chatPacketLimit() - prefix.length());
        for(int i = 0; i < chunks.size; i++){
            String toSend = prefix + chunks.get(i);
            if(i == 0) Call.sendChatMessage(toSend);
            else arc.util.Timer.schedule(() -> Call.sendChatMessage(toSend), i * 1.1f);
        }
    }

    private static boolean isColorTag(String tag){
        if(tag == null || tag.length() < 2) return false;
        if(tag.equals("[]")) return true;
        if(tag.startsWith("[#") && tag.endsWith("]")) return true;
        return tag.charAt(0) == '[' && tag.charAt(tag.length() - 1) == ']' && tag.charAt(1) != '/' && !tag.contains("=") && tag.length() <= 20;
    }

    private static boolean startsWithColorTag(String s){
        if(s == null || s.isEmpty() || s.charAt(0) != '[') return false;
        int end = s.indexOf(']');
        return end >= 2 && isColorTag(s.substring(0, end + 1));
    }

    private static boolean hasVisibleText(CharSequence s){
        return !Strings.stripColors(s.toString()).isBlank();
    }

    /** Split a (possibly color-tagged) message on word boundaries so each packet fits {@code maxLen}. */
    private static Seq<String> splitChatByWords(String styled, int maxLen){
        Seq<String> chunks = new Seq<>();
        if(styled == null || styled.isEmpty()) return chunks;
        if(styled.length() <= maxLen){
            chunks.add(styled);
            return chunks;
        }

        Seq<String> words = new Seq<>();
        Seq<String> colorBefore = new Seq<>();
        String lastColor = "";
        String colorAtWordStart = "";
        StringBuilder word = new StringBuilder();
        int i = 0, n = styled.length();
        while(i < n){
            char ch = styled.charAt(i);
            if(ch == '['){
                int end = styled.indexOf(']', i);
                if(end != -1){
                    String tag = styled.substring(i, end + 1);
                    if(word.length() == 0 && isColorTag(tag)){
                        colorAtWordStart = tag.equals("[]") ? "" : tag;
                    }
                    word.append(tag);
                    if(isColorTag(tag)) lastColor = tag.equals("[]") ? "" : tag;
                    i = end + 1;
                    continue;
                }
            }
            if(Character.isWhitespace(ch)){
                if(word.length() > 0){
                    words.add(word.toString());
                    colorBefore.add(colorAtWordStart);
                    word.setLength(0);
                }
                colorAtWordStart = lastColor;
                i++;
                continue;
            }
            if(word.length() == 0) colorAtWordStart = lastColor;
            word.append(ch);
            i++;
        }
        if(word.length() > 0){
            words.add(word.toString());
            colorBefore.add(colorAtWordStart);
        }

        StringBuilder current = new StringBuilder();
        boolean needSpace = false;
        for(int w = 0; w < words.size; w++){
            String piece = words.get(w);
            String before = colorBefore.get(w);
            if(!before.isEmpty() && !startsWithColorTag(piece)) piece = before + piece;
            int extra = needSpace ? 1 : 0;
            if(current.length() + extra + piece.length() <= maxLen){
                if(needSpace) current.append(' ');
                current.append(piece);
                needSpace = true;
                continue;
            }
            if(hasVisibleText(current)){
                chunks.add(current.toString());
                current.setLength(0);
                needSpace = false;
            }
            if(piece.length() <= maxLen){
                current.append(piece);
                needSpace = true;
            }else{
                String prefix = before;
                int pos = 0;
                while(pos < piece.length()){
                    if(current.length() == 0 && !prefix.isEmpty() && !startsWithColorTag(piece.substring(pos))){
                        current.append(prefix);
                    }
                    if(piece.charAt(pos) == '['){
                        int end = piece.indexOf(']', pos);
                        if(end != -1){
                            String tag = piece.substring(pos, end + 1);
                            if(current.length() + tag.length() > maxLen && hasVisibleText(current)){
                                chunks.add(current.toString());
                                current.setLength(0);
                                if(!prefix.isEmpty()) current.append(prefix);
                            }
                            current.append(tag);
                            if(isColorTag(tag)) prefix = tag.equals("[]") ? "" : tag;
                            pos = end + 1;
                            continue;
                        }
                    }
                    if(current.length() + 1 > maxLen && hasVisibleText(current)){
                        chunks.add(current.toString());
                        current.setLength(0);
                        if(!prefix.isEmpty()) current.append(prefix);
                    }
                    current.append(piece.charAt(pos));
                    pos++;
                }
                needSpace = true;
            }
        }
        if(hasVisibleText(current)) chunks.add(current.toString());
        return chunks;
    }

    public static CommandHandler.CommandResponse handleClientCommand(String message){
        return handleClientCommand(message, true);
    }

    /** If send is false, only commands will be sent to the server */
    public static CommandHandler.CommandResponse handleClientCommand(String message, boolean send){
        //check if it's a command
        CommandHandler.CommandResponse response = ClientVars.clientCommandHandler.handleMessage(message, player);
        if(response.type == CommandHandler.ResponseType.noCommand){ //no command to handle
            String msg = Main.INSTANCE.sign(message);
            Events.fire(new ClientChatEvent(message));
            var prefix = netServer.clientCommands.getPrefix();
            if(send || message.startsWith(prefix)){
                Call.sendChatMessage(msg);
            }
            if(message.startsWith(prefix + "sync")){ // /sync
                ClientVars.syncing = true;
            }else if (!message.startsWith(prefix)){ // Only fire when not running any command
                Events.fire(new EventType.SendChatMessageEvent(msg));
            }
        }else{
            //a command was sent, now get the output
            if(response.type != CommandHandler.ResponseType.valid){
                String text;

                //send usage
                if(response.type == CommandHandler.ResponseType.manyArguments){
                    text = (arc.Core.bundle.get("gl.ui.chat.1") + " ") + response.command.text + "[gray] " + response.command.paramText;
                }else if(response.type == CommandHandler.ResponseType.fewArguments){
                    text = (arc.Core.bundle.get("gl.ui.chat.2") + " ") + response.command.text + "[gray] " + response.command.paramText;
                }else{ //unknown command
                    int minDst = 0;
                    CommandHandler.Command closest = null;

                    for(CommandHandler.Command command : ClientVars.clientCommandHandler.getCommandList()){
                        int dst = Strings.levenshtein(command.text, response.runCommand);
                        if(dst < 3 && (closest == null || dst < minDst)){
                            minDst = dst;
                            closest = command;
                        }
                    }

                    if(closest != null){
                        text = arc.Core.bundle.get("gl.ui.chat.3") + closest.text + "[]\"?";
                    }else{
                        text = arc.Core.bundle.get("gl.ui.chat.4");
                    }
                }

                player.sendMessage(text);
            }
        }

        return response;
    }

    public void toggle(){

        if(!shown){
            scene.setKeyboardFocus(chatfield);
            shown = true;
            if(mobile){
                TextInput input = new TextInput();
                input.maxLength = maxTextLength;
                input.accepted = text -> {
                    chatfield.setText(text);
                    sendMessage();
                    hide();
                    Core.input.setOnscreenKeyboardVisible(false);
                };
                input.canceled = this::hide;
                Core.input.getTextInput(input);
            }else{
                chatfield.fireClick();
            }
        }else{
            //sending chat has a delay; workaround for issue #1943
            Time.runTask(2f, () -> {
                scene.setKeyboardFocus(null);
                shown = false;
                scrollPos = 0;
                alertScroll = 0;
                sendMessage();
                UploadDialog.INSTANCE.clearImages();
            });
        }
    }

    public void hide(){
        hide(true);
    }

    public void hide(boolean clearInput){
        scene.setKeyboardFocus(null);
        shown = false;
        UploadDialog.INSTANCE.clearImages();
        if(clearInput) clearChatInput();
    }

    public void updateChat(){
        String text = mode.normalizedPrefix() + history.get(historyPos);
        updateMaxLength(text);
        chatfield.setText(text);
        updateCursor();
    }

    public void nextMode(){
        ChatMode prev = mode;

        do{
            mode = mode.next();
        }while(!mode.isValid());

        if(chatfield.getText().startsWith(prev.normalizedPrefix())){
            chatfield.setText(mode.normalizedPrefix() + chatfield.getText().substring(prev.normalizedPrefix().length()));
        }else{
            chatfield.setText(mode.normalizedPrefix());
        }

        updateCursor();
    }

    public void clearChatInput(){
        historyPos = 0;
        history.set(0, "");
        chatfield.setText(mode.normalizedPrefix());
        updateCursor();
    }

    public void updateCursor(){
        chatfield.setCursorPosition(chatfield.getText().length());
    }

    public boolean shown(){
        return shown;
    }

    /**
     * Adds a ChatMessage.
     * @param message     The message as formatted by the server
     * @param sender      The sender of the message
     * @param background  The background color of the message
     * @param prefix      The client-added prefix of the message, such as the wrench icon
     * @param unformatted The raw text of the message without the sender header
     */
    public ChatMessage addMessage(String message, String sender, Color background, String prefix, String unformatted){
        if(sender == null && message == null) return null;

        if(Core.settings.getBool("hidejoinleave") && sender == null && message != null){
            String clean = Strings.stripColors(message);
            if(clean.contains("joined!") || clean.contains("left!") || clean.contains("присоединился") || clean.contains("покинул")
                    || clean.contains("left the server") || clean.contains("joined the server") || clean.contains("вышел с сервера") || clean.contains("зашёл на сервер")){
                return new ChatMessage(null, null, null, null, null);
            } else if (clean.contains("Successfully set your name")) {
                return new ChatMessage(null, null, null, null, null);
            }
        }

        ChatMessage msg = new ChatMessage(message, sender, background == null ? null : background.cpy(), prefix, unformatted);

        if(msg.message != null) {
            messages.insert(0, msg);

            if (messages.size >= 100) {
                var oldMsg = messages.get(99);
                if (oldMsg.attachments != null) oldMsg.attachments.each(Texture::dispose);
                oldMsg.attachments = null;
                oldMsg.buttons = null;
            }
            if (Core.settings.getBool("enablechatlimit") && messages.size > Core.settings.getInt("chatlimit", 1000)) {
                messages.pop();
            }
            doFade(6);
            if(scrollPos > 0) scrollPos++;
        }
        return msg; // Возвращаем объект, чтобы NetClient не упал
    }

    /** Alias for {@link #addMessage(String)} that returns a ChatMessage since return type changes are binary incompatible and break mods */
    public ChatMessage addMsg(String message) {
        return addMessage(message, null, null, "", message);
    }

    /** Adds a message, see {@link #addMsg} for ChatMessage return type */
    public void addMessage(String message) {
        // GL: local messages (from the client and mods, e.g. player.sendMessage) get clickable coordinates too
        NetClient.findCoords(addMsg(message));
    }

    public static boolean alertChat(){
        return settings.getBool("alertchat");
    }

    /** Вырезать цвета из чужих сообщений чата. */
    public static boolean forceStripColor(){
        return settings.getBool("forcestripcolor");
    }

    /** Распространять forcestripcolor на собственные отправленные сообщения. */
    public static boolean forceStripColorSelf(){
        return settings.getBool("forcestripcolorself");
    }

    /** При forcestripcolor вырезать и цвет ника (иначе ник остаётся окрашенным). */
    public static boolean forceStripNickColor(){
        return settings.getBool("forcestripnickcolor");
    }

    /** Один int на три галочки — по нему перекрашивается уже показанная история. */
    private static int stripMode(){
        return (forceStripColor() ? 1 : 0) | (forceStripColorSelf() ? 2 : 0) | (forceStripNickColor() ? 4 : 0);
    }

    /** Пересобирает formattedMessage у показанных сообщений, чтобы галочки действовали сразу, а не только на новые. */
    private void restripe(){
        for(ChatMessage m : messages) m.format();
        for(ChatMessage m : alerts) m.format();
    }

    /** Куда сейчас пишутся уведомления: в панель уведомлений или в обычный чат. */
    public Seq<ChatMessage> alertTarget(){
        return alertChat() ? alerts : messages;
    }

    /** Уведомление: при включенной настройке alertchat уходит в панель над чатом, иначе в обычный чат. */
    public ChatMessage addAlert(String message){
        if(!alertChat()) return addMsg(message);
        if(message == null) return null;

        ChatMessage msg = new ChatMessage(message, null, null, "", message);
        alerts.insert(0, msg);
        if(alerts.size > 100) alerts.pop();
        if(alertScroll > 0) alertScroll++;
        return msg;
    }

    /** Заново показывает обновленное уведомление (сбрасывает его затухание). */
    public void refreshAlert(ChatMessage msg, float fadeSeconds){
        if(alertChat()) msg.alertAt = Time.millis();
        else doFade(fadeSeconds);
    }

    public void doFade(float seconds){
        fadetime += seconds/3; // Seconds/3 since this is scaled by 3 anyways fadetime -= Time.delta / 180f;
        fadetime = Math.min(fadetime, messagesShown);
    }

    public static class ClickableArea {
        public int start, end;
        public Runnable clicked;

        public ClickableArea(int start, int end, Runnable clicked) {
            this.start = start;
            this.end = end;
            this.clicked = clicked;
        }
    }

    public static class ChatMessage{
        /** The sender (i.e. "bar") */
        @Nullable public String sender;
        /** Ник, как его прислал сервер: {@link #sender} после проверки подписи переписывается под имя сертификата (Main.kt). */
        @Nullable public final String rawSender;
        /** The full formatted message **as sent by the server** (i.e. "[bar]: hello", but with color tags) */
        @Nullable public String message;
        /** The message as reformatted by the client (i.e. "(checkmark) [bar]: hello" but with color tags */
        public String formattedMessage = "";
        /** The background color of the message. */
        @Nullable public Color backgroundColor;
        /** The prefix of the message, as added by the client.  This is usually an icon, such as a wrench or checkmark. */
        public String prefix;
        /** The content of the message (i.e. "gg") */
        public String unformatted;
        @Nullable public Seq<Texture> attachments = new Seq<>(0); // This seq is deleted after 100 new messages to save ram
        public float start, height;
        @Nullable public Seq<ClickableArea> buttons = new Seq<>(0); // This seq is deleted after 100 new messages to save ram

        /** The real time at which the message was received */
        public long receivedAt = Time.millis();
        /** Время последнего показа в панели уведомлений, от него считается затухание */
        public long alertAt = receivedAt;

        /**
         * Creates a new ChatMessage.
         * @param message     The message as formatted by the server
         * @param sender      The sender of the message
         * @param color       The background color of the message
         * @param prefix      The client-added prefix of the message, such as the wrench icon
         * @param unformatted The raw text of the message without the sender header
         */
        public ChatMessage(String message, String sender, Color color, String prefix, String unformatted){
            this.message = message;
            this.sender = sender;
            this.rawSender = sender;
            this.prefix = prefix;
            this.unformatted = unformatted;
            backgroundColor = color;
            format(false);
        }

        public ChatMessage addButton(int start, int end, Runnable clicked) {
            String stripped = Strings.stripColors(formattedMessage);
            int len = stripped.length();

            start -= newlineOffset(stripped, start);
            end -= newlineOffset(stripped, end);

            if (start < 0 || end > len || start > end) {
                Log.warn("Trying to add button to @ at indices @ to @; this is invalid!", stripped, start, end);
                return this;
            }

            if (buttons != null) {
                start += bracketOffset(formattedMessage, start);
                end += bracketOffset(formattedMessage, end);
                buttons.add(new ClickableArea(start, end, clicked));
                buttons.shrink();
            }

            return this;
        }

        public ChatMessage addButton(String text, Runnable clicked) {
            var stripped = Strings.stripColors(text);
            int i = Strings.stripColors(formattedMessage).indexOf(stripped);
            return i < 0 ? this : addButton(i, i + stripped.length(), clicked);
        }

        /** Count how many newlines occur before the target. */
        private int newlineOffset(String text, int target) { // FINISHME: Turn run.continuation into an int and just set it to -1 for \n wraps instead of parsing them here?
            int newlines = 0, nonNewlines = 0;

            for (int i = 0; i < text.length(); i++) {
                if (nonNewlines == target) break; // Enough good characters

                if (text.charAt(i) == '\n') newlines++; // Newline: increase offset
                else nonNewlines++; // Normal character: increase normal character count
            }
            return newlines;
        }

        /** We have to work around "[[" by offsetting by 1 for each pair of them as they are transformed to "[" in the message. */
        private int bracketOffset(String text, int end) {
            int offset = 0;
            end = Math.min(end, text.length()); // Make sure it's capped by text length

            for (int i = 0; i < end; i++) {
                if (text.charAt(i) == '[') {
                    int first = i;

                    while (i + 1 < end && text.charAt(i + 1) == '[') i++; // Count consecutive [
                    int consecutiveBrackets = i - first + 1;
                    if (consecutiveBrackets % 2 == 0) offset += consecutiveBrackets / 2; // Only add the offset if there's an even number of brackets; otherwise they are used in formatting.
                }
            }
            return offset;
        }

        public ChatMessage clearButtons() {
            if (buttons != null) buttons.clear();
            return this;
        }

        /**
         * Текст сообщения для отрисовки с учётом настроек forcestripcolor*.
         * Вырезаются теги только из formattedMessage — message и unformatted остаются оригинальными,
         * поэтому настройка обратима и не ломает сверку подписей (она идёт по message/unformatted).
         */
        private String displayMessage(){
            if(message == null) return "";
            if(!forceStripColor()) return message;
            if(isOwn() && !forceStripColorSelf()) return message;
            return stripMessageColors(message, rawSender != null ? rawSender : sender, forceStripNickColor());
        }

        /**
         * Сообщение для отрисовки при вырезании цветов: шапка (теги статуса, уровень, ник) остаётся байт в байт
         * как прислал сервер, теги вырезаются только из тела, куда вставлен [white]. Plain-координаты при этом
         * не меняются - на них держатся кликабельные области (см. addButton/bracketOffset), поэтому ник не съезжает.
         * Собрать тело из plain и вставить в него sender нельзя: литеральная '[' шапки + "[color]" ника сливаются
         * в escape "[[", и начало ника переставало ловить клик.
         * @param rawSender ник, как его прислал сервер (Player.coloredName), а не переписанный verification'ом sender
         * @return текст для formattedMessage; если ника в сообщении нет и шапку не определить - полностью plain
         */
        public static String stripMessageColors(String message, @Nullable String rawSender, boolean stripNickColor){
            String plain = Strings.stripColors(message);
            if(stripNickColor) return plain;

            String nick = rawSender == null ? "" : Strings.stripColors(rawSender);
            int cut = nick.isEmpty() ? -1 : plain.indexOf(nick);
            if(cut >= 0){
                cut += nick.length();
            }else{
                // ник в сообщении разошёлся с player.name (<AFK> и уровень приходят отдельным пакетом
                // переименования) - тогда окрашиваем всю шапку целиком
                cut = plain.indexOf(':');
            }
            int end = cut < 0 ? -1 : rawIndexOf(message, cut);
            // [white], а не []: в шапке могут свои теги, и один pop снимает только верхний из них,
            // оставляя тело сообщения окрашенным. Сервер делает так же (NetServer.chatFormatter).
            return end < 0 ? plain : message.substring(0, end) + "[white]" + Strings.stripColors(message.substring(end));
        }

        /** Индекс в raw-тексте символа с номером plainIndex в stripColors(raw); обход повторяет stripColors. */
        private static int rawIndexOf(String raw, int plainIndex){
            int plain = 0, i = 0;
            while(i < raw.length()){
                if(raw.charAt(i) == '['){
                    int length = Strings.parseColorMarkupPublic(raw, i + 1, raw.length());
                    if(length >= 0){
                        i += length + 2; // цветовой тег не даёт ни одного видимого символа
                        continue;
                    }
                }
                if(plain == plainIndex) return i;
                i++;
                plain++;
            }
            return -1;
        }

        /** Своё ли это сообщение (эхо сервера на только что отправленное). */
        private boolean isOwn(){
            String raw = rawSender != null ? rawSender : sender;
            if(raw == null || player == null) return false;
            String nick = Strings.stripColors(raw).trim();
            return !nick.isEmpty() && nick.equalsIgnoreCase(Strings.stripColors(player.name).trim());
        }

        private void format(boolean moveButtons) {
            int initial = Strings.stripColors(formattedMessage).length();
            if(sender == null){ //no sender, this is a server message?
                formattedMessage = prefix + (message == null ? "" : message);
            } else {
                formattedMessage = prefix + displayMessage();
            }
            if (moveButtons && buttons != null) {
                int shift = Strings.stripColors(formattedMessage).length() - initial;
                for (var b : buttons) { // FINISHME: Store original button texts, reformat message, adjust start, end as needed.
                    b.start += shift;
                    b.end += shift;
                }
            }
        }

        public void format() {
            format(true);
        }
    }

    private enum ChatMode{
        normal(""),
        team("/t"),
        // set disableadminchatifsolo to true if you want to hide admin chat as a solo admin.
        admin("/a", () -> (Server.current.adminui()) && (!settings.getBool("disableadminchatifsolo") || Groups.player.count(p -> p.admin) > 1)),
        staff("/s", () -> Server.fish.b() && settings.getBool("fish-staff", false)),
        client("!c");

        public String prefix;
        public Boolp valid;
        public static final ChatMode[] all = values();

        ChatMode(String prefix){
            this.prefix = prefix;
            this.valid = () -> true;
        }

        ChatMode(String prefix, Boolp valid){
            this.prefix = prefix;
            this.valid = valid;
        }

        public ChatMode next(){
            return all[(ordinal() + all.length + (input.ctrl() ? -1 : 1)) % all.length]; // ctrl to cycle backwards (we cant use shift as steam exists)
        }

        public String normalizedPrefix(){
            return prefix.isEmpty() ? "" : prefix + " ";
        }

        public boolean isValid(){
            return valid.get();
        }
    }
}
