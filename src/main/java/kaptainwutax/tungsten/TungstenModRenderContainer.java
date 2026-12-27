package kaptainwutax.tungsten;

import kaptainwutax.tungsten.render.Renderer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;

public class TungstenModRenderContainer {
    public static final Collection<Renderer> BLOCK_PATH_RENDERER = Collections.synchronizedCollection(new ArrayList<>());
    public static final Collection<Renderer> RUNNING_PATH_RENDERER = Collections.synchronizedCollection(new ArrayList<>());
    public static final Collection<Renderer> RENDERERS = Collections.synchronizedCollection(new ArrayList<>());
    public static final Collection<Renderer> ERROR = Collections.synchronizedCollection(new ArrayList<>());
    public static final Collection<Renderer> TEST = Collections.synchronizedCollection(new ArrayList<>());
    public static final Collection<Renderer> COMBAT_TRAJECTORY = Collections.synchronizedCollection(new ArrayList<>());
    public static final Collection<Renderer> BREAK_PLAN = Collections.synchronizedCollection(new ArrayList<>());
    public static final Collection<Renderer> SELECTION = Collections.synchronizedCollection(new ArrayList<>());
    public static final Collection<Renderer> PLACE_PLAN = Collections.synchronizedCollection(new ArrayList<>());
    public static final Collection<Renderer> FLIGHT = Collections.synchronizedCollection(new ArrayList<>());
}
