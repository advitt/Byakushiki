package kaptainwutax.tungsten.render;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

public class Cuboid extends Renderer {
    public Vec3d start;
    public Vec3d size;

    public Cuboid() {
        this(Vec3d.ZERO, Vec3d.ZERO, Color.WHITE);
    }

    public Cuboid(Vec3d pos) {
        this(pos, new Vec3d(1, 1, 1), Color.WHITE);
    }

    public Cuboid(Box box, Color color) {
        this(new Vec3d(box.minX, box.minY, box.minZ), new Vec3d(box.maxX, box.maxY, box.maxZ), color);
    }

    public Cuboid(Vec3d start, Vec3d size, Color color) {
        this.start = start;
        this.size = size;
    }

    @Override
    public BlockPos getPos() {
        Vec3d vec = this.start.add(this.size.getX() / 2, this.size.getY() / 2, this.size.getZ() / 2);
        return BlockPos.ofFloored(vec.x, vec.y, vec.z);
    }
}
