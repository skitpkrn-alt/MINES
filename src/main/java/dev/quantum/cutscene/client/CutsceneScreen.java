package dev.quantum.cutscene.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.*;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.network.chat.Component;
import org.joml.Matrix4f;
import org.watermedia.api.player.videolan.VideoPlayer;

public class CutsceneScreen extends Screen {
    public CutsceneScreen() {
        super(Component.literal("Quantum Cutscene"));
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return false;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, width, height, 0xFF000000);
        graphics.flush();

        VideoPlayer player = ClientCutscene.player();
        if (player == null || player.width() <= 1 || player.height() <= 1) return;

        // รักษาสัดส่วนวิดีโอ เหลือขอบดำ
        float scale = Math.min((float) width / player.width(), (float) height / player.height());
        float w = player.width() * scale;
        float h = player.height() * scale;
        float x = (width - w) / 2;
        float y = (height - h) / 2;

        RenderSystem.setShader(GameRenderer::getPositionTexShader);
        RenderSystem.setShaderColor(1, 1, 1, 1);
        RenderSystem.setShaderTexture(0, player.texture());
        Matrix4f matrix = graphics.pose().last().pose();
        BufferBuilder buffer = Tesselator.getInstance().getBuilder();
        buffer.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
        buffer.vertex(matrix, x, y + h, 0).uv(0, 1).endVertex();
        buffer.vertex(matrix, x + w, y + h, 0).uv(1, 1).endVertex();
        buffer.vertex(matrix, x + w, y, 0).uv(1, 0).endVertex();
        buffer.vertex(matrix, x, y, 0).uv(0, 0).endVertex();
        BufferUploader.drawWithShader(buffer.end());
    }
}
