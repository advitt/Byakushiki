package kaptainwutax.tungsten.helpers.render;

import kaptainwutax.tungsten.path.Node;
import kaptainwutax.tungsten.path.blockSpaceSearchAssist.BlockNode;
import kaptainwutax.tungsten.render.Renderer;

import java.util.Collection;
import java.util.List;

/**
 * Server-side no-op stub for client debug rendering calls.
 */
public class RenderHelper {
    public static void renderBlockPath(List<BlockNode> nodes, int nextNodeIDX) {}
    public static void renderPathCurrentlyExecuted() {}
    public static void renderPathSoFar(BlockNode n) {}
    public static void renderPathSoFar(Node n) {}
    public static void renderNode(Node n) {}
    public static void renderNode(Node n, Collection<Renderer> renderer) {}
    public static void renderNodeConnection(Node child, Node parent) {}
    public static void renderNodeConnection(BlockNode child, BlockNode parent) {}
    public static void clearRenderers() {}
}
