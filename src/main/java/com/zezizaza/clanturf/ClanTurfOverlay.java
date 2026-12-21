/*
 * Copyright (c) 2026, Q
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE LIABLE FOR
 * ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
 * (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
 * LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
 * ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
 * SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package com.zezizaza.clanturf;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Polygon;
import java.awt.Stroke;
import java.awt.geom.Path2D;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.inject.Inject;
import net.runelite.api.Client;
import net.runelite.api.Perspective;
import net.runelite.api.Player;
import net.runelite.api.Point;
import net.runelite.api.WorldView;
import net.runelite.api.coords.LocalPoint;
import net.runelite.api.coords.WorldPoint;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;

/**
 * Paints claimed tiles as clan territory: each tile is filled in its clan's color, but the
 * outline is drawn only on edges that border empty ground or a rival. Shared edges between
 * same-clan tiles are skipped, so a solid block reads as one region with one border instead
 * of a thousand little squares.
 *
 * <p>Against open ground a clan's border runs along the tile edge (so whole perimeters join
 * cleanly); where two clans touch, each pulls its border a couple of pixels inside its own
 * tiles, so the shared edge shows two near-touching colored lines - a clear seam even
 * between similar colors. Cutting a path through a rival's block outlines the slice.
 */
class ClanTurfOverlay extends Overlay
{
	/** Don't paint tiles further than this many tiles from the player (perf + clutter). */
	private static final int MAX_DRAW_DISTANCE = 32;
	/** Within this distance tiles are full strength; from here out to MAX they fade to nothing. */
	private static final int FADE_FULL_DIST = 12;
	/** Show the boundary only within this many tiles of the GE (hidden beyond, like the tiles). */
	private static final int BOUNDARY_MARGIN = 30;
	/** How long a newly claimed (or taken-over) tile takes to fade in, in milliseconds. */
	private static final long FADE_IN_MS = 500;
	/** Most a single frame may advance the fade clock; a hitch longer than this no longer skips the fade. */
	private static final long FADE_MAX_STEP_MS = 40;
	/** How long the single-tile "taken from a rival" wall pop lasts, in milliseconds. */
	private static final long STEAL_WALL_MS = 600;
	/** Peak height of the steal-pop wall (independent of the boundary tile-wall settings). */
	private static final int STEAL_WALL_HEIGHT = 60;
	/** How long each tile's fade-out lasts on a reset/clear dissolve, in milliseconds. Kept short so
	 * the random start delay below dominates and the tiles clearly pop out at different times. */
	private static final long DISSOLVE_MS = 300;
	/** Max random per-tile start delay for the dissolve, so tiles fade out in a staggered ripple. */
	private static final long DISSOLVE_STAGGER_MS = 900;

	/**
	 * Pixels a shared (clan-vs-clan) border is pulled toward its own tile, so two touching clans
	 * render two near-touching lines. Larger = further apart; ~1 makes them sit edge-to-edge.
	 */
	private static final double RIVAL_INSET_PX = 1.5;

	// Butt caps + miter joins: no cap overhang, so collinear tile edges meet exactly instead of
	// stacking a bright dot at every shared corner. Each tile's edges are chained into one path.
	private static final Stroke EDGE_STROKE =
			new BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER);

	// Edge classification from edgeType().
	private static final int EDGE_SKIP = 0; // neighbour is same clan -> internal, don't draw
	private static final int EDGE_FULL = 1; // neighbour is empty -> border on the true tile edge
	private static final int EDGE_RIVAL = 2; // neighbour is a rival -> border inset a few pixels

	/**
	 * The boundary rests as a flat ground line and only rises into a wall briefly when the lead
	 * changes hands, then settles back down - so the tall-wall overdraw of foreground
	 * objects lasts ~1s per takeover instead of all the time.
	 */
	// Takeover animation timing is live-tunable from config (Boundary animation section).
	private static final Stroke BARRIER_TOP_STROKE =
			new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND);
	/** Barrier tint before any clan owns tiles. */
	private static final Color BOUNDARY_DEFAULT = Color.WHITE;
	/** Border-map tag for filler when the GE is unclaimed, so white pockets merge with each other. */
	private static final String FILLER_UNCLAIMED = "__ct_unclaimed__";
	private static final int SPARKLE_BRIGHT = 150;   // max brightness added at a tile's peak

	private final Client client;
	private final ClanTurfPlugin plugin;
	private final ClanTurfConfig config;

	/** Per-tile fade-in: when each tile was first seen (or last changed clan). */
	private final Map<Long, Appear> appearing = new HashMap<>();
	/** Last non-empty tile-&gt;clan snapshot, so a reset/clear can dissolve what was on screen. */
	private final Map<Long, String> lastOwners = new HashMap<>();
	/** Tiles currently fading out (reset/clear dissolve): tile key -&gt; {clan, start time}. */
	private final Map<Long, Dissolve> dissolving = new HashMap<>();
	/** Fade-in state for claim-triggered pre-claims (filler + gap slivers) while Show Pre-Claims is off. */
	private final Map<Long, Appear> preAppear = new HashMap<>();
	private long seenDissolveFlash;
	private int lastWorld = -1; // wipe per-tile memory on a world hop so nothing bleeds across worlds
	/** Virtual clock for fade-ins: advances with real time but by at most FADE_MAX_STEP_MS per rendered frame,
	 *  so a long frame hitch (world-hop scene load) can't use up a fade before the tiles are ever drawn. */
	private long fadeClock;
	private long lastFrameMs;
	/** Smoothed resting boundary/filler color: eases to a new owner color instead of snapping (null = unset). */
	private Color restFrom;
	private Color restTo;
	private long restSince;

	private static final class Appear
	{
		final String clan;
		final long since;
		final boolean steal; // taken from a different clan (drives the single-tile wall-on-steal pop)

		Appear(String clan, long since, boolean steal)
		{
			this.clan = clan;
			this.since = since;
			this.steal = steal;
		}
	}

	/** One fading-out tile during a reset/clear dissolve: its clan color and when its fade starts. */
	private static final class Dissolve
	{
		final String clan;
		final long start;

		Dissolve(String clan, long start)
		{
			this.clan = clan;
			this.start = start;
		}
	}

	@Inject
	ClanTurfOverlay(Client client, ClanTurfPlugin plugin, ClanTurfConfig config)
	{
		this.client = client;
		this.plugin = plugin;
		this.config = config;
		setPosition(OverlayPosition.DYNAMIC);
		setPriority(PRIORITY_LOW);
		setLayer(OverlayLayer.ABOVE_SCENE);
	}

	@Override
	public Dimension render(Graphics2D graphics)
	{
		Player local = client.getLocalPlayer();
		if (local == null)
		{
			return null;
		}
		WorldView wv = local.getWorldView();
		if (wv == null)
		{
			return null;
		}

		long realNow = System.currentTimeMillis();
		fadeClock += lastFrameMs == 0 ? 0 : Math.min(Math.max(0, realNow - lastFrameMs), FADE_MAX_STEP_MS);
		lastFrameMs = realNow;

		int world = client.getWorld();
		if (world != lastWorld)
		{
			// New world: the old world's tiles and animations don't belong here. Forget them so the
			// new world's claims fade in fresh, instead of every changed tile popping a wall-on-steal.
			lastWorld = world;
			appearing.clear();
			dissolving.clear();
			lastOwners.clear();
			preAppear.clear();
			restTo = null; // start the resting color fresh so the new world's owner color fades in
		}

		Collection<ClanTurfPoint> claims = plugin.getDisplayClaims();
		final WorldPoint playerLocation = local.getWorldLocation();

		// Boundary shows only near the GE (matches the tiles, and avoids the broken fragments
		// you get trying to draw it from far away).
		if (config.showBoundary() && GrandExchangeArea.near(playerLocation, BOUNDARY_MARGIN))
		{
			drawBoundary(graphics, wv);
		}

		// Reset/clear dissolve: fade the last on-screen tiles out (staggered) instead of a hard cut.
		// Runs even when claims are already empty (post-wipe), so it sits before the early return.
		long dnow = System.currentTimeMillis();
		long flash = plugin.getDissolveFlashMs();
		if (flash != seenDissolveFlash)
		{
			seenDissolveFlash = flash;
			startDissolve(dnow);
		}
		if (!dissolving.isEmpty())
		{
			drawDissolving(graphics, wv, playerLocation, dnow);
		}

		// Snail trail: the fading slime the model leaves as it moves, under the solid claims below.
		drawTrail(graphics, wv, playerLocation, dnow);
		// Eraser: a white flash on tiles just wiped, fading to nothing.
		drawEraseFlash(graphics, wv, playerLocation, dnow);

		final int plane = wv.getPlane();
		final int alpha = config.fillOpacity();
		final boolean outline = config.drawOutline();

		// Who owns each claimed tile, in canonical world coords, so we can test neighbours cheaply.
		Map<Long, String> owner = new HashMap<>(Math.max(16, claims.size() * 2));
		for (ClanTurfPoint p : claims)
		{
			if (p.getZ() != plane)
			{
				continue;
			}
			WorldPoint w = WorldPoint.fromRegion(p.getRegionId(), p.getRegionX(), p.getRegionY(), p.getZ());
			owner.put(key(w.getX(), w.getY()), p.getClanName());
		}

		// Two wall tiles can't be walked, so they can never be claimed the normal way. When the nearby
		// trigger tile is claimed, mirror its clan onto them here, in the render-local owner map only, so
		// they merge and border exactly like real claimed tiles instead of notching the boundary inward.
		// This map never reaches the server or the scoreboard count, so these tiles stay uncounted.
		mirrorClaim(owner, 3188, 3480, 3189, 3479);
		mirrorClaim(owner, 3187, 3477, 3188, 3478);
		mirrorClaim(owner, 3174, 3469, 3173, 3468);
		mirrorClaim(owner, 3141, 3474, 3141, 3476); // center pocket filled from the tile 2 south
		mirrorClaim(owner, 3141, 3479, 3141, 3477); // center pocket filled from the tile 2 north
		mirrorClaim(owner, 3145, 3470, 3147, 3470); // center pocket filled from the tile 2 west
		mirrorClaim(owner, 3150, 3470, 3148, 3470); // center pocket filled from the tile 2 east

		// Pre-claims (the unwalkable filler pockets + the diagonal-wall gap slivers). Show Pre-Claims ON:
		// the solid-GE look - everything shown in the GE owner's color (white when unclaimed), tagged in the
		// border map so the owner's tiles merge and rivals double-line. OFF: the decluttered look - a
		// pre-claim only shows where a real claim borders it, in that claim's color, fading in.
		String leader = plugin.getBoundaryLeader();
		String fillerId = leader != null ? leader : FILLER_UNCLAIMED;
		Map<Long, String> border = new HashMap<>(owner);
		long nowPre = fadeClock;
		Set<Long> activePre = new HashSet<>();
		if (GrandExchangeArea.near(playerLocation, BOUNDARY_MARGIN))
		{
			if (config.showPreClaims())
			{
				for (WorldPoint f : GrandExchangeArea.filler())
				{
					border.putIfAbsent(key(f.getX(), f.getY()), fillerId);
				}
				drawFiller(graphics, wv, plane, playerLocation, border, fillerId, alpha, outline);
			}
			else
			{
				// Edge filler fills where a claim touches it. A tile deeper inside a pocket has no claimed
				// neighbor, so it fills only once every neighbor around it is claimed, filled, or wall -
				// the pocket closes in from its edges as claims surround it.
				Map<Long, String> fillerClan = new HashMap<>();
				for (WorldPoint f : GrandExchangeArea.filler())
				{
					String c = fillSource(owner, f.getX(), f.getY());
					if (c != null)
					{
						fillerClan.put(key(f.getX(), f.getY()), c);
					}
				}
				// A filler tile also takes the color of a neighboring filler tile that filled from a claim, so a
				// pocket fills from either side. One tile deep only, so a big pocket doesn't fill whole.
				Map<Long, String> fromClaims = new HashMap<>(fillerClan);
				for (WorldPoint f : GrandExchangeArea.filler())
				{
					long fk = key(f.getX(), f.getY());
					if (fillerClan.containsKey(fk) || isCenterTile(f.getX(), f.getY()))
					{
						continue;
					}
					String c = neighbourClan(fromClaims, f.getX(), f.getY());
					if (c != null)
					{
						fillerClan.put(fk, c);
					}
				}
				boolean grew = true;
				while (grew)
				{
					grew = false;
					for (WorldPoint f : GrandExchangeArea.filler())
					{
						long fk = key(f.getX(), f.getY());
						if (fillerClan.containsKey(fk) || isCenterTile(f.getX(), f.getY()))
						{
							continue;
						}
						String c = surroundingClan(owner, fillerClan, f.getX(), f.getY());
						if (c != null)
						{
							fillerClan.put(fk, c);
							grew = true;
						}
					}
				}
				border.putAll(fillerClan);
				drawActiveFiller(graphics, wv, plane, playerLocation, border, owner, alpha, outline,
						nowPre, activePre, fillerClan);
			}
			// The diagonal-wall gap slivers are always claim-triggered, regardless of the toggle, and only
			// fill when BOTH the tiles they border are claimed.
			drawGapTriangles(graphics, wv, plane, playerLocation, owner, alpha, nowPre, activePre);
		}
		// Forget fade state for pre-claims that aren't active this frame, so they fade in again next time.
		preAppear.keySet().retainAll(activePre);

		if (claims.isEmpty())
		{
			return null;
		}

		if (!owner.isEmpty())
		{
			lastOwners.clear();
			lastOwners.putAll(owner); // remember the latest tiles so a wipe can dissolve them
		}
		appearing.keySet().retainAll(owner.keySet()); // forget tiles that are gone

		final long now = System.currentTimeMillis();

		// Takeover window, shared by the sparkle and the near-player tile walls.
		long animStart = plugin.getAnimStartMs();
		long animTotal = animTotalMs();
		long animEl = now - animStart;
		boolean inAnim = animStart > 0 && animEl >= 0 && animEl < animTotal;
		String animClan = inAnim ? plugin.getBoundaryLeader() : null;

		// Overall window envelope: fades the whole effect out over the last 300ms. Each tile's own
		// pulse (computed per tile below) is multiplied by this, so the shimmer brightness and the
		// tile-wall height both breathe in and out on that same per-tile pulse.
		double winEnv = 0.0;
		if (inAnim)
		{
			long fadeOut = 300;
			winEnv = animEl > animTotal - fadeOut
					? Math.max(0.0, (animTotal - animEl) / (double) fadeOut) : 1.0;
		}
		boolean doSparkle = inAnim && config.tileWalls() && config.sparkleIntensity() > 0;
		// Near-player tile walls: a small banded wall on the conquering clan's tiles within a radius
		// of the player, rising/falling with that tile's own shimmer pulse. Radius-bounded so it
		// stays a local flourish instead of hundreds of walls across the whole GE.
		boolean doTileWalls = inAnim && config.tileWalls() && config.tileWallHeight() > 0;

		for (ClanTurfPoint point : claims)
		{
			if (point.getZ() != plane)
			{
				continue;
			}

			WorldPoint stored = WorldPoint.fromRegion(
					point.getRegionId(), point.getRegionX(), point.getRegionY(), point.getZ());
			String clan = point.getClanName();
			Color base = ClanTurfColors.forClan(clan);
			int sx = stored.getX();
			int sy = stored.getY();

			for (WorldPoint wp : WorldPoint.toLocalInstance(wv, stored))
			{
				if (wp.getPlane() != plane)
				{
					continue;
				}
				double dist = playerLocation == null ? 0 : wp.distanceTo(playerLocation);
				if (dist >= MAX_DRAW_DISTANCE)
				{
					continue;
				}
				LocalPoint lp = LocalPoint.fromWorld(wv, wp);
				if (lp == null)
				{
					continue;
				}

				Polygon poly = Perspective.getCanvasTilePoly(client, lp);
				if (poly == null || poly.npoints < 4)
				{
					continue;
				}

				// Start the fade the first time the tile is actually drawable on screen - after the scene point and
				// polygon exist. Starting it earlier let the 0.5s timer run out unseen while the map was still loading
				// after a world hop, so the tiles then popped in fully opaque.
				Appear a = appearing.get(key(sx, sy));
				if (a == null || !a.clan.equals(clan))
				{
					// a != null here means the clan changed - the tile was taken from a rival.
					a = new Appear(clan, fadeClock, a != null);
					appearing.put(key(sx, sy), a);
				}
				double fade = fadeFactor(dist) * appearFactor(a, fadeClock); // distance ghosting + fade-in

				// One per-tile pulse (0..1) drives BOTH the shimmer brightness and the tile-wall
				// height, so a tile's wall rises and falls in lockstep with its own shimmer fade.
				double tw = 0.0;
				if ((doSparkle || doTileWalls) && clan.equals(animClan))
				{
					// 2D hash -> decorrelated phase + a per-tile speed, so neighbours twinkle
					// independently instead of marching in waves.
					int hsh = (sx * 73856093) ^ (sy * 19349663);
					hsh ^= (hsh >>> 13);
					hsh *= 0x85ebca6b;
					hsh ^= (hsh >>> 16);
					double phase = ((hsh >>> 8) & 0xFFFF) / 65535.0;
					double freqVar = 0.6 + ((hsh & 0xFF) / 255.0) * 0.9;
					double speed = config.sparkleSpeed() / 10.0;
					double s = Math.sin(2 * Math.PI * (now / 1000.0 * speed * freqVar + phase));
					tw = Math.pow(Math.max(0.0, s), 3) * winEnv;
				}

				if (alpha > 0)
				{
					int r = base.getRed();
					int g = base.getGreen();
					int b = base.getBlue();
					if (doSparkle && tw > 0)
					{
						int add = (int) Math.round(tw * (config.sparkleIntensity() / 100.0) * SPARKLE_BRIGHT);
						r = Math.min(255, r + add);
						g = Math.min(255, g + add);
						b = Math.min(255, b + add);
					}
					graphics.setColor(new Color(r, g, b, (int) Math.round(alpha * fade)));
					graphics.fill(poly);
				}

				// Tile wall on the same shimmering tiles within the radius: its height tracks the
				// same per-tile pulse, so it rises and falls exactly as that square fades in/out.
				if (doTileWalls && tw > 0 && dist <= config.tileWallRadius())
				{
					int wallH = (int) Math.round(tw * config.tileWallHeight());
					if (wallH > 0)
					{
						drawTileWall(graphics, wv, lp, plane, wallH, base, fade);
					}
				}

				// Wall-on-steal: a single short wall pops on a tile taken from a rival, rising then
				// falling over STEAL_WALL_MS, synced to the fade - no shimmer, no radius gate.
				// With the snail trail on, it already pops a wall on every tile you step onto (steals
				// included), so skip the dedicated steal pop here to avoid two walls on the stolen tile.
				if (config.tileWalls() && a.steal && !config.snailTrail())
				{
					long stealEl = fadeClock - a.since;
					if (stealEl >= 0 && stealEl < STEAL_WALL_MS)
					{
						double st = stealEl / (double) STEAL_WALL_MS;
						int wallH = (int) Math.round(Math.sin(Math.PI * st) * STEAL_WALL_HEIGHT);
						if (wallH > 0)
						{
							drawTileWall(graphics, wv, lp, plane, wallH, base, fade);
						}
					}
				}

				if (outline)
				{
					// Reuse the fill's own corner points so the outline stays locked to the ground
					// (corner order SW, SE, NE, NW). Empty-facing edges draw on the true tile edge
					// so perimeters join; only clan-vs-clan edges inset. Edge alpha fades with
					// distance too, so the whole tile ghosts in as you approach.
					// Brightened a touch; opacity is live-tunable and fades with distance.
					Color edge = brighten(base, 60, (int) Math.round(config.outlineOpacity() * fade));
					int[] xp = poly.xpoints;
					int[] yp = poly.ypoints;
					double ccx = (xp[0] + xp[1] + xp[2] + xp[3]) / 4.0;
					double ccy = (yp[0] + yp[1] + yp[2] + yp[3]) / 4.0;

					// `border` = claims + filler, so a real tile merges with same-owner filler and
					// double-lines against it when a rival holds the GE.
					drawTileOutline(graphics, edge,
							edgeType(border.get(key(sx, sy - 1)), clan, GrandExchangeArea.contains(sx, sy - 1)),
							edgeType(border.get(key(sx + 1, sy)), clan, GrandExchangeArea.contains(sx + 1, sy)),
							edgeType(border.get(key(sx, sy + 1)), clan, GrandExchangeArea.contains(sx, sy + 1)),
							edgeType(border.get(key(sx - 1, sy)), clan, GrandExchangeArea.contains(sx - 1, sy)),
							xp, yp, ccx, ccy);
				}
			}
		}

		return null;
	}

	/**
	 * The GE boundary/filler resting color, eased: white until the owner is known, then it fades to the owner's
	 * color over FADE_IN_MS instead of snapping (the snap is the pop you see after a world hop, when the owner
	 * arrives with the tile download). Uses the hitch-proof fade clock. Safe to call many times per frame.
	 */
	private Color restColor()
	{
		String leader = plugin.getBoundaryLeader();
		Color target = leader == null ? BOUNDARY_DEFAULT : ClanTurfColors.forClan(leader);
		if (restTo == null)
		{
			restFrom = target;
			restTo = target;
			restSince = fadeClock - FADE_IN_MS;
		}
		else if (!target.equals(restTo))
		{
			restFrom = lerp(restFrom, restTo, clamp01((fadeClock - restSince) / (double) FADE_IN_MS));
			restTo = target;
			restSince = fadeClock;
		}
		return lerp(restFrom, restTo, clamp01((fadeClock - restSince) / (double) FADE_IN_MS));
	}

	/**
	 * The boundary's current color: the GE owner's clan color, white ({@link #BOUNDARY_DEFAULT}) when
	 * unclaimed, blended old -> new mid-takeover exactly like the boundary line - so the filler always
	 * matches the boundary's color and transition.
	 */
	private Color boundaryColorNow()
	{
		Color rest = restColor();
		long animStartMs = plugin.getAnimStartMs();
		Color animFrom = plugin.getAnimFrom();
		Color animTo = plugin.getAnimTo();
		long elapsed = System.currentTimeMillis() - animStartMs;
		if (animStartMs <= 0 || animFrom == null || animTo == null || elapsed >= animTotalMs())
		{
			return rest;
		}
		return lerp(animFrom, animTo, clamp01(ClanTurfAnim.colorMix(config, elapsed)));
	}

	/**
	 * Draws the filler pockets, all in the GE owner's current color (white when unclaimed), using the
	 * same fill + border logic real tiles use against the merged {@code border} map. Because every
	 * filler tile carries {@code fillerId} (the GE owner), the owner's own claimed tiles merge with it,
	 * a rival's tiles double-line against it, and both flip automatically when the GE changes hands.
	 * No fade or wall - filler is structural, so it sits settled under the live, animated tiles.
	 */
	private void drawFiller(Graphics2D graphics, WorldView wv, int plane, WorldPoint playerLocation,
			Map<Long, String> border, String fillerId, int alpha, boolean outline)
	{
		Color base = boundaryColorNow();
		Color edge = brighten(base, 60, config.outlineOpacity());
		for (WorldPoint tile : GrandExchangeArea.filler())
		{
			int sx = tile.getX();
			int sy = tile.getY();
			for (WorldPoint wp : WorldPoint.toLocalInstance(wv, tile))
			{
				if (wp.getPlane() != plane
						|| (playerLocation != null && wp.distanceTo(playerLocation) >= MAX_DRAW_DISTANCE))
				{
					continue;
				}
				LocalPoint lp = LocalPoint.fromWorld(wv, wp);
				if (lp == null)
				{
					continue;
				}
				Polygon poly = Perspective.getCanvasTilePoly(client, lp);
				if (poly == null || poly.npoints < 4)
				{
					continue;
				}
				if (alpha > 0)
				{
					graphics.setColor(new Color(base.getRed(), base.getGreen(), base.getBlue(), alpha));
					graphics.fill(poly);
				}
				if (outline)
				{
					int[] xp = poly.xpoints;
					int[] yp = poly.ypoints;
					double ccx = (xp[0] + xp[1] + xp[2] + xp[3]) / 4.0;
					double ccy = (yp[0] + yp[1] + yp[2] + yp[3]) / 4.0;
					drawTileOutline(graphics, edge,
							edgeType(border.get(key(sx, sy - 1)), fillerId, GrandExchangeArea.contains(sx, sy - 1)),
							edgeType(border.get(key(sx + 1, sy)), fillerId, GrandExchangeArea.contains(sx + 1, sy)),
							edgeType(border.get(key(sx, sy + 1)), fillerId, GrandExchangeArea.contains(sx, sy + 1)),
							edgeType(border.get(key(sx - 1, sy)), fillerId, GrandExchangeArea.contains(sx - 1, sy)),
							xp, yp, ccx, ccy);
				}
			}
		}
	}

	/**
	 * Show Pre-Claims OFF (decluttered): draw a filler pocket only where a real claim borders it, in that
	 * claim's color, fading in, with the same merged outline a claimed tile gets - so pockets fill in as
	 * tiles are taken rather than being shown all the time.
	 */
	private void drawActiveFiller(Graphics2D graphics, WorldView wv, int plane, WorldPoint playerLocation,
			Map<Long, String> border, Map<Long, String> owner, int alpha, boolean outline, long now,
			Set<Long> activePre, Map<Long, String> fillerClan)
	{
		// The four unreachable center tiles fill only once every tile in their ring is filled. Add them to
		// the border map first so the surrounding tiles' outlines merge with them instead of drawing a line.
		String centerClan = centerRingClan(owner);
		if (centerClan != null)
		{
			for (int[] c : GrandExchangeArea.centerTiles())
			{
				border.put(key(c[0], c[1]), centerClan);
			}
		}
		for (WorldPoint tile : GrandExchangeArea.filler())
		{
			// filledNeighbour, not claimedNeighbour: a mirrored wall tile is its own claim in the owner
			// map, so it fills in its own color even when none of its orthogonal neighbours are claimed.
			String clan = owner.get(key(tile.getX(), tile.getY()));
			if (clan == null)
			{
				clan = fillerClan.get(key(tile.getX(), tile.getY()));
			}
			if (clan != null)
			{
				drawPreClaimTile(graphics, wv, plane, playerLocation, tile.getX(), tile.getY(), clan,
						border, alpha, outline, now, activePre);
			}
		}
		if (centerClan != null)
		{
			for (int[] c : GrandExchangeArea.centerTiles())
			{
				drawPreClaimTile(graphics, wv, plane, playerLocation, c[0], c[1], centerClan,
						border, alpha, outline, now, activePre);
			}
		}
	}

	/** Fills one pre-claim tile in a clan's color with fade-in, plus its merged outline against the border. */
	private void drawPreClaimTile(Graphics2D graphics, WorldView wv, int plane, WorldPoint playerLocation,
			int sx, int sy, String clan, Map<Long, String> border, int alpha, boolean outline, long now,
			Set<Long> activePre)
	{
		double fade = preFade(key(sx, sy), clan, now, activePre);
		Color base = ClanTurfColors.forClan(clan);
		for (WorldPoint wp : WorldPoint.toLocalInstance(wv, new WorldPoint(sx, sy, plane)))
		{
			if (wp.getPlane() != plane
					|| (playerLocation != null && wp.distanceTo(playerLocation) >= MAX_DRAW_DISTANCE))
			{
				continue;
			}
			LocalPoint lp = LocalPoint.fromWorld(wv, wp);
			if (lp == null)
			{
				continue;
			}
			Polygon poly = Perspective.getCanvasTilePoly(client, lp);
			if (poly == null || poly.npoints < 4)
			{
				continue;
			}
			double dist = playerLocation == null ? 0 : wp.distanceTo(playerLocation);
			double f = fadeFactor(dist) * fade;
			if (alpha > 0)
			{
				graphics.setColor(new Color(base.getRed(), base.getGreen(), base.getBlue(),
						(int) Math.round(alpha * f)));
				graphics.fill(poly);
			}
			if (outline)
			{
				int[] xp = poly.xpoints;
				int[] yp = poly.ypoints;
				double ccx = (xp[0] + xp[1] + xp[2] + xp[3]) / 4.0;
				double ccy = (yp[0] + yp[1] + yp[2] + yp[3]) / 4.0;
				Color edge = brighten(base, 60, (int) Math.round(config.outlineOpacity() * f));
				drawTileOutline(graphics, edge,
						edgeType(border.get(key(sx, sy - 1)), clan, GrandExchangeArea.contains(sx, sy - 1)),
						edgeType(border.get(key(sx + 1, sy)), clan, GrandExchangeArea.contains(sx + 1, sy)),
						edgeType(border.get(key(sx, sy + 1)), clan, GrandExchangeArea.contains(sx, sy + 1)),
						edgeType(border.get(key(sx - 1, sy)), clan, GrandExchangeArea.contains(sx - 1, sy)),
						xp, yp, ccx, ccy);
			}
		}
	}

	/** The clan filling the center's ring if every ring tile is claimed or an active filler, else null. */
	private String centerRingClan(Map<Long, String> owner)
	{
		String clan = null;
		for (int[] r : GrandExchangeArea.centerRing())
		{
			String c = owner.get(key(r[0], r[1]));
			if (c == null)
			{
				c = claimedNeighbour(owner, r[0], r[1]);
			}
			if (c == null)
			{
				return null; // a ring tile isn't filled yet, so the center stays empty
			}
			if (clan == null)
			{
				clan = c;
			}
		}
		return clan;
	}

	/**
	 * The diagonal-wall gap triangles: filled (with their wall edge outlined) only when BOTH tiles the
	 * triangle borders are claimed, in that claim's color, fading in. Always on, regardless of the toggle.
	 * The two interior edges meet the claims (no line); the hypotenuse along the wall carries the outline.
	 */
	private void drawGapTriangles(Graphics2D graphics, WorldView wv, int plane, WorldPoint playerLocation,
			Map<Long, String> owner, int alpha, long now, Set<Long> activePre)
	{
		if (alpha <= 0)
		{
			return;
		}
		for (GrandExchangeArea.GapFill gap : GrandExchangeArea.gapFills())
		{
			// A bordering tile counts if it's a real claim OR a filled (claim-adjacent) pre-claim pocket -
			// so a triangle whose second edge is a booth still fills once that booth is filled.
			String a = filledNeighbour(owner, gap.neighbourA[0], gap.neighbourA[1]);
			String b = filledNeighbour(owner, gap.neighbourB[0], gap.neighbourB[1]);
			// An unwalkable filler tile on one edge can't be claimed against, so it must not hold the gap back:
			// claiming the other edge alone fills it.
			// The other edge must be an actual claim: filledNeighbour also counts a tile that merely sits next to
			// a claim, which would let a claim one tile further away fill the gap.
			if (a == null && isFillerTile(gap.neighbourA)
					&& owner.get(key(gap.neighbourB[0], gap.neighbourB[1])) != null)
			{
				a = b;
			}
			else if (b == null && isFillerTile(gap.neighbourB)
					&& owner.get(key(gap.neighbourA[0], gap.neighbourA[1])) != null)
			{
				b = a;
			}
			if (a == null || b == null)
			{
				continue; // both bordering tiles must be filled for it to show at all
			}
			long k = key(gap.tile[0], gap.tile[1]);
			String clan;
			double fade;
			if (a.equals(b))
			{
				// A single clan owns both edges: (re)commit to that color, resetting the fade on a change.
				clan = a;
				fade = preFade(k, clan, now, activePre);
			}
			else
			{
				// Edges owned by different clans: keep whatever color already committed (a rival taking one
				// edge must not flip it), and only stay visible if a color was ever established.
				Appear committed = preAppear.get(k);
				if (committed == null)
				{
					continue;
				}
				clan = committed.clan;
				activePre.add(k);
				fade = appearFactor(committed, now);
			}
			Polygon poly = projectShape(wv, plane, playerLocation, gap.triangle);
			if (poly == null)
			{
				continue;
			}
			double dist = playerLocation == null ? 0
					: new WorldPoint(gap.tile[0], gap.tile[1], plane).distanceTo(playerLocation);
			double f = fadeFactor(dist) * fade;
			Color base = ClanTurfColors.forClan(clan);
			graphics.setColor(new Color(base.getRed(), base.getGreen(), base.getBlue(),
					(int) Math.round(alpha * f)));
			graphics.fill(poly);
		}
	}

	/** Mirrors the trigger tile's clan onto an unwalkable wall tile in the render-local owner map. */
	private void mirrorClaim(Map<Long, String> owner, int tx, int ty, int fx, int fy)
	{
		String clan = owner.get(key(tx, ty));
		if (clan != null)
		{
			owner.put(key(fx, fy), clan);
		}
	}

	/** The clan filling tile (x, y): its own claim, or the claim that fills it as a pre-claim pocket. */
	private static String filledNeighbour(Map<Long, String> owner, int x, int y)
	{
		String c = owner.get(key(x, y));
		return c != null ? c : claimedNeighbour(owner, x, y);
	}

	/** True if (x, y) is an unwalkable filler tile inside the GE, which no claim can ever land on. */
	private static boolean isFillerTile(int[] t)
	{
		WorldPoint wp = new WorldPoint(t[0], t[1], 0);
		return GrandExchangeArea.contains(wp) && !GrandExchangeArea.claimable(wp);
	}

	/** The clan of the first orthogonal neighbor of (x, y) found in the map, or null. */
	private static String neighbourClan(Map<Long, String> map, int x, int y)
	{
		int[][] steps = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
		for (int[] s : steps)
		{
			if (!fillBlocked(x, y, x + s[0], y + s[1]))
			{
				String c = map.get(key(x + s[0], y + s[1]));
				if (c != null)
				{
					return c;
				}
			}
		}
		return null;
	}

	/** True if the filler tile (x, y) must not fill from its neighbor (sx, sy), per {@link #NO_FILL_FROM}. */
	private static boolean fillBlocked(int x, int y, int sx, int sy)
	{
		for (int[] n : NO_FILL_FROM)
		{
			if (n[0] == x && n[1] == y && n[2] == sx && n[3] == sy)
			{
				return true;
			}
		}
		return false;
	}

	/** Filler tiles that must not fill from one specific neighbor: {x, y, sourceX, sourceY}. The mirrored wall
	 *  tile 3188,3478 (stepping 3187,3477) would otherwise spill the fill onto the deeper tile behind it. */
	private static final int[][] NO_FILL_FROM = {{3188, 3479, 3188, 3478}, {3187, 3479, 3187, 3478}};

	/** The clan of a claimed orthogonal neighbor that is allowed to fill the filler tile (x, y), or null. */
	private static String fillSource(Map<Long, String> owner, int x, int y)
	{
		int[][] steps = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
		for (int[] s : steps)
		{
			int nx = x + s[0];
			int ny = y + s[1];
			String c = fillBlocked(x, y, nx, ny) ? null : owner.get(key(nx, ny));
			if (c != null)
			{
				return c;
			}
		}
		return null;
	}

	/** True for the four unreachable center tiles, which fill by their own ring rule. */
	private static boolean isCenterTile(int x, int y)
	{
		for (int[] c : GrandExchangeArea.centerTiles())
		{
			if (c[0] == x && c[1] == y)
			{
				return true;
			}
		}
		return false;
	}

	/**
	 * The clan an interior filler tile should fill with, or null. Every orthogonal neighbor must be claimed,
	 * an already-filled filler tile, or outside the GE (wall); the first such neighbor's clan is used.
	 */
	private static String surroundingClan(Map<Long, String> owner, Map<Long, String> filled, int x, int y)
	{
		int[][] steps = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
		String clan = null;
		for (int[] s : steps)
		{
			int nx = x + s[0];
			int ny = y + s[1];
			String c = owner.get(key(nx, ny));
			if (c == null)
			{
				c = filled.get(key(nx, ny));
			}
			if (c != null)
			{
				if (clan == null)
				{
					clan = c;
				}
			}
			else if (GrandExchangeArea.contains(nx, ny))
			{
				return null;
			}
		}
		return clan;
	}

	/** The clan claiming an orthogonal neighbour of (x, y), or null if none is claimed. */
	private static String claimedNeighbour(Map<Long, String> owner, int x, int y)
	{
		String c = owner.get(key(x + 1, y));
		if (c == null)
		{
			c = owner.get(key(x - 1, y));
		}
		if (c == null)
		{
			c = owner.get(key(x, y + 1));
		}
		if (c == null)
		{
			c = owner.get(key(x, y - 1));
		}
		return c;
	}

	/**
	 * Fade-in factor (0..1) for a claim-triggered pre-claim, keyed by its tile. Resets when it first
	 * activates or its clan changes, then ramps over {@link #FADE_IN_MS}. Records the key as active so the
	 * caller can prune fade state for pre-claims that dropped out.
	 */
	private double preFade(long k, String clan, long now, Set<Long> activePre)
	{
		activePre.add(k);
		Appear a = preAppear.get(k);
		if (a == null || !a.clan.equals(clan))
		{
			a = new Appear(clan, now, false);
			preAppear.put(k, a);
		}
		return appearFactor(a, now);
	}

	/**
	 * Projects a small polygon of fractional world coords to a canvas polygon, or null if any vertex is
	 * off-screen or past the draw distance. Each vertex projects directly (no global clip), so it is
	 * correct at any camera angle. A world point (wx, wy) maps to the local point that many tiles from its
	 * containing tile's center.
	 */
	private Polygon projectShape(WorldView wv, int plane, WorldPoint playerLocation, double[][] corners)
	{
		int size = Perspective.LOCAL_TILE_SIZE;
		Polygon poly = new Polygon();
		for (double[] c : corners)
		{
			int tx = (int) Math.floor(c[0]);
			int ty = (int) Math.floor(c[1]);
			if (playerLocation != null
					&& new WorldPoint(tx, ty, plane).distanceTo(playerLocation) >= MAX_DRAW_DISTANCE)
			{
				return null;
			}
			LocalPoint center = LocalPoint.fromWorld(wv, new WorldPoint(tx, ty, plane));
			if (center == null)
			{
				return null;
			}
			int lx = center.getX() + (int) Math.round((c[0] - (tx + 0.5)) * size);
			int ly = center.getY() + (int) Math.round((c[1] - (ty + 0.5)) * size);
			Point pt = Perspective.localToCanvas(client, new LocalPoint(lx, ly, wv), plane);
			if (pt == null)
			{
				return null;
			}
			poly.addPoint(pt.getX(), pt.getY());
		}
		return poly.npoints >= 3 ? poly : null;
	}

	/**
	 * Empty neighbour -> border on the tile edge; same clan -> skip; rival -> inset border. An empty
	 * neighbour that is <em>outside</em> the GE is skipped too: that edge lies on the GE perimeter, where
	 * the boundary line already draws it, so drawing the tile border there just doubles the line (and
	 * splits into two on uneven ground).
	 */
	private static int edgeType(String neighbour, String clan, boolean neighbourInGe)
	{
		if (neighbour == null)
		{
			return neighbourInGe ? EDGE_FULL : EDGE_SKIP;
		}
		return neighbour.equals(clan) ? EDGE_SKIP : EDGE_RIVAL;
	}

	/**
	 * Draws one border edge in the clan color. A full edge sits on the true tile corners so
	 * perimeters join; a rival edge is nudged a couple of pixels toward the tile centre so two
	 * touching clans render two near-touching lines. Both endpoints shift equally, so straight
	 * multi-tile borders stay continuous.
	 */
	/**
	 * Draws a tile's visible border edges as ONE stroked path. Chaining the edges (rather than
	 * four separate {@code drawLine} calls with square caps) means shared corners join cleanly
	 * instead of stacking a brighter dot where translucent caps overlapped. Full edges sit on the
	 * true corners so neighbouring tiles' borders meet; rival edges are nudged inward so two
	 * touching clans render two near-touching lines.
	 */
	private void drawTileOutline(Graphics2D graphics, Color color,
			int tSouth, int tEast, int tNorth, int tWest,
			int[] xp, int[] yp, double cx, double cy)
	{
		List<int[]> segs = new ArrayList<>(4);
		addSeg(segs, tSouth, xp[0], yp[0], xp[1], yp[1], cx, cy);
		addSeg(segs, tEast, xp[1], yp[1], xp[2], yp[2], cx, cy);
		addSeg(segs, tNorth, xp[2], yp[2], xp[3], yp[3], cx, cy);
		addSeg(segs, tWest, xp[3], yp[3], xp[0], yp[0], cx, cy);
		if (segs.isEmpty())
		{
			return;
		}

		// Greedily chain segments that share an endpoint into continuous polylines.
		Path2D.Double path = new Path2D.Double();
		boolean[] used = new boolean[segs.size()];
		for (int i = 0; i < segs.size(); i++)
		{
			if (used[i])
			{
				continue;
			}
			int[] s = segs.get(i);
			used[i] = true;
			path.moveTo(s[0], s[1]);
			path.lineTo(s[2], s[3]);
			int ex = s[2];
			int ey = s[3];
			boolean extended = true;
			while (extended)
			{
				extended = false;
				for (int j = 0; j < segs.size(); j++)
				{
					if (used[j])
					{
						continue;
					}
					int[] t = segs.get(j);
					if (t[0] == ex && t[1] == ey)
					{
						path.lineTo(t[2], t[3]);
						ex = t[2];
						ey = t[3];
						used[j] = true;
						extended = true;
						break;
					}
					if (t[2] == ex && t[3] == ey)
					{
						path.lineTo(t[0], t[1]);
						ex = t[0];
						ey = t[1];
						used[j] = true;
						extended = true;
						break;
					}
				}
			}
		}

		graphics.setColor(color);
		graphics.setStroke(EDGE_STROKE);
		graphics.draw(path);
	}

	/** Adds one border edge to the list, applying the rival inset; skips internal edges. */
	private static void addSeg(List<int[]> segs, int type,
			int x1, int y1, int x2, int y2, double cx, double cy)
	{
		if (type == EDGE_SKIP)
		{
			return;
		}
		if (type == EDGE_RIVAL)
		{
			double mx = (x1 + x2) / 2.0;
			double my = (y1 + y2) / 2.0;
			double len = Math.hypot(cx - mx, cy - my);
			if (len > 1e-3)
			{
				int ox = (int) Math.round((cx - mx) / len * RIVAL_INSET_PX);
				int oy = (int) Math.round((cy - my) / len * RIVAL_INSET_PX);
				x1 += ox;
				y1 += oy;
				x2 += ox;
				y2 += oy;
			}
		}
		segs.add(new int[]{x1, y1, x2, y2});
	}

	private static long key(int x, int y)
	{
		return ((long) x << 20) | (y & 0xFFFFF);
	}

	/** 0 -> 1 over FADE_IN_MS from when the tile first appeared, so new claims ghost in. */
	private static double appearFactor(Appear a, long now)
	{
		if (a == null)
		{
			return 1.0;
		}
		long elapsed = now - a.since;
		if (elapsed >= FADE_IN_MS)
		{
			return 1.0;
		}
		return Math.max(0.0, elapsed / (double) FADE_IN_MS);
	}

	/** 1.0 within FADE_FULL_DIST, ramping down to 0 at MAX_DRAW_DISTANCE. */
	private static double fadeFactor(double dist)
	{
		if (dist <= FADE_FULL_DIST)
		{
			return 1.0;
		}
		if (dist >= MAX_DRAW_DISTANCE)
		{
			return 0.0;
		}
		return (MAX_DRAW_DISTANCE - dist) / (double) (MAX_DRAW_DISTANCE - FADE_FULL_DIST);
	}

	/**
	 * Seeds the dissolve from the last on-screen tiles, each with a random start delay so they fade
	 * out in a staggered ripple rather than all at once.
	 */
	private void startDissolve(long now)
	{
		dissolving.clear();
		for (Map.Entry<Long, String> e : lastOwners.entrySet())
		{
			long stagger = (long) (Math.random() * DISSOLVE_STAGGER_MS);
			dissolving.put(e.getKey(), new Dissolve(e.getValue(), now + stagger));
		}
	}

	/** Paints the fading-out tiles of a reset/clear dissolve, dropping each when its fade finishes. */
	private void drawDissolving(Graphics2D graphics, WorldView wv, WorldPoint playerLocation, long now)
	{
		int baseAlpha = config.fillOpacity();
		int plane = wv.getPlane();
		Iterator<Map.Entry<Long, Dissolve>> it = dissolving.entrySet().iterator();
		while (it.hasNext())
		{
			Map.Entry<Long, Dissolve> e = it.next();
			Dissolve d = e.getValue();
			long el = now - d.start;
			if (el >= DISSOLVE_MS)
			{
				it.remove();
				continue;
			}
			double f = el <= 0 ? 1.0 : 1.0 - (el / (double) DISSOLVE_MS); // 1 -> 0 over DISSOLVE_MS
			int sx = (int) (e.getKey() >> 20);
			int sy = (int) (e.getKey() & 0xFFFFF);
			Color base = ClanTurfColors.forClan(d.clan);
			WorldPoint stored = new WorldPoint(sx, sy, plane);
			for (WorldPoint wp : WorldPoint.toLocalInstance(wv, stored))
			{
				if (wp.getPlane() != plane)
				{
					continue;
				}
				double dist = playerLocation == null ? 0 : wp.distanceTo(playerLocation);
				if (dist >= MAX_DRAW_DISTANCE)
				{
					continue;
				}
				LocalPoint lp = LocalPoint.fromWorld(wv, wp);
				if (lp == null)
				{
					continue;
				}
				Polygon poly = Perspective.getCanvasTilePoly(client, lp);
				if (poly == null || poly.npoints < 4)
				{
					continue;
				}
				if (baseAlpha > 0)
				{
					int a = (int) Math.round(baseAlpha * fadeFactor(dist) * f);
					graphics.setColor(new Color(base.getRed(), base.getGreen(), base.getBlue(), a));
					graphics.fill(poly);
				}
			}
		}
	}

	/**
	 * Paints the snail trail: tiles the character model recently passed over, each fading from full to
	 * nothing over the plugin's fade window. Purely cosmetic - it draws under the solid claims, so the
	 * every-other tiles you actually claim stay solid while the skipped in-between tiles fade away. The
	 * plugin prunes expired tiles; this only reads and skips any that are already past the fade.
	 */
	private void drawTrail(Graphics2D graphics, WorldView wv, WorldPoint playerLocation, long now)
	{
		Map<WorldPoint, Long> trail = plugin.getTrail();
		if (trail.isEmpty())
		{
			return;
		}
		Color base = plugin.getTrailColor();
		if (base == null)
		{
			return;
		}
		long fadeMs = plugin.getTrailFadeMs();
		int baseAlpha = config.fillOpacity();
		int plane = wv.getPlane();
		for (Map.Entry<WorldPoint, Long> e : trail.entrySet())
		{
			long age = now - e.getValue();
			if (age < 0 || age >= fadeMs)
			{
				continue;
			}
			double f = 1.0 - age / (double) fadeMs; // 1 -> 0 over the fade window
			WorldPoint stored = e.getKey();
			if (stored.getPlane() != plane)
			{
				continue;
			}
			for (WorldPoint wp : WorldPoint.toLocalInstance(wv, stored))
			{
				if (wp.getPlane() != plane)
				{
					continue;
				}
				double dist = playerLocation == null ? 0 : wp.distanceTo(playerLocation);
				if (dist >= MAX_DRAW_DISTANCE)
				{
					continue;
				}
				LocalPoint lp = LocalPoint.fromWorld(wv, wp);
				if (lp == null)
				{
					continue;
				}
				Polygon poly = Perspective.getCanvasTilePoly(client, lp);
				if (poly == null || poly.npoints < 4)
				{
					continue;
				}
				double fade = fadeFactor(dist) * f;
				if (baseAlpha > 0)
				{
					int a = (int) Math.round(baseAlpha * fade);
					graphics.setColor(new Color(base.getRed(), base.getGreen(), base.getBlue(), a));
					graphics.fill(poly);
				}
				// Outline each square on its own (all four edges) so a trail tile reads like its own
				// little claim, the border fading out on the same curve as the fill.
				if (config.drawOutline())
				{
					graphics.setColor(brighten(base, 60, (int) Math.round(config.outlineOpacity() * fade)));
					graphics.setStroke(EDGE_STROKE);
					graphics.draw(poly);
				}

				// Cascade wall: reuse the steal-pop shape, keyed to the tile's age (time since the model
				// entered it), so a wall pops as you cross each tile and ripples out behind you, fading
				// with the tile. Tied to Tile walls, so turning walls off leaves the trail as a plain fade.
				if (config.tileWalls())
				{
					double st = age / (double) STEAL_WALL_MS;
					if (st >= 0 && st < 1.0)
					{
						int wallH = (int) Math.round(Math.sin(Math.PI * st) * STEAL_WALL_HEIGHT);
						if (wallH > 0)
						{
							drawTileWall(graphics, wv, lp, plane, wallH, base, fade);
						}
					}
				}
			}
		}
	}

	/**
	 * Draws the offline eraser's white flash: each just-erased tile flashes white and fades to nothing
	 * over the plugin's flash window, so wiping a colored tile reads as a quick "reclaim to neutral".
	 */
	private void drawEraseFlash(Graphics2D graphics, WorldView wv, WorldPoint playerLocation, long now)
	{
		Map<WorldPoint, Long> flash = plugin.getEraseFlash();
		if (flash.isEmpty())
		{
			return;
		}
		long ms = plugin.getEraseFlashMs();
		int plane = wv.getPlane();
		for (Map.Entry<WorldPoint, Long> e : flash.entrySet())
		{
			long age = now - e.getValue();
			if (age < 0 || age >= ms)
			{
				continue;
			}
			double f = 1.0 - age / (double) ms;
			WorldPoint stored = e.getKey();
			if (stored.getPlane() != plane)
			{
				continue;
			}
			for (WorldPoint wp : WorldPoint.toLocalInstance(wv, stored))
			{
				if (wp.getPlane() != plane)
				{
					continue;
				}
				double dist = playerLocation == null ? 0 : wp.distanceTo(playerLocation);
				if (dist >= MAX_DRAW_DISTANCE)
				{
					continue;
				}
				LocalPoint lp = LocalPoint.fromWorld(wv, wp);
				if (lp == null)
				{
					continue;
				}
				Polygon poly = Perspective.getCanvasTilePoly(client, lp);
				if (poly == null || poly.npoints < 4)
				{
					continue;
				}
				int a = (int) Math.round(200 * fadeFactor(dist) * f);
				graphics.setColor(new Color(255, 255, 255, a));
				graphics.fill(poly);
			}
		}
	}

	/**
	 * Draws the boundary. It's a flat leader-colored line at rest; when the lead changes hands
	 * it rises into a wall in the old leader's color, swaps to the new color at the peak, and
	 * drops back to flat - a brief takeover flourish so the tall-wall overdraw isn't
	 * permanent.
	 */
	private void drawBoundary(Graphics2D graphics, WorldView wv)
	{
		// The committed leader and the takeover animation are driven by the plugin (debounced on
		// the game thread); the overlay just renders whatever state it exposes.
		long animStartMs = plugin.getAnimStartMs();
		Color animFrom = plugin.getAnimFrom();
		Color animTo = plugin.getAnimTo();

		Color rest = restColor();

		final int barrierAlpha = config.barrierOpacity();
		final int maxHeight = config.barrierHeight();

		// Choreography: small rise -> fall -> full rise -> hold -> final fall. Color fades
		// old->new on the small rise, new->old on the fall, old->new again on the full rise,
		// then holds new. The rise-to-top (d1+d2+d3) is meant to match the sound length.
		final long d1 = Math.max(1, config.smallRiseMs());   // small rise up
		final long d2 = Math.max(1, config.smallFallMs());   // small rise back down
		final long d3 = Math.max(1, config.fullRiseMs());    // full rise to the top
		final long hold = config.holdMs();                   // pause at the top
		final long d5 = Math.max(1, config.fallMs());        // final descent
		final double h1 = clamp01(config.smallRiseHeightPct() / 100.0);

		final long tFallStart = d1;
		final long tFullStart = d1 + d2;
		final long tTop = d1 + d2 + d3;
		final long tHoldEnd = tTop + hold;
		final long totalMs = tHoldEnd + d5;

		long elapsed = System.currentTimeMillis() - animStartMs;

		if (animStartMs <= 0 || elapsed >= totalMs || animFrom == null || animTo == null)
		{
			// Resting: a flat leader-colored line on the ground.
			drawBarrier(graphics, wv, brighten(rest, 60, config.outlineOpacity()),
					new Color(rest.getRed(), rest.getGreen(), rest.getBlue(), barrierAlpha), 0);
			return;
		}

		double h;
		if (elapsed < tFallStart)
		{
			double t = elapsed / (double) d1;                // small rise
			h = easeInOut(t) * h1;
		}
		else if (elapsed < tFullStart)
		{
			double t = (elapsed - tFallStart) / (double) d2; // fall back down
			h = h1 * (1.0 - easeInOut(t));
		}
		else if (elapsed < tTop)
		{
			double t = (elapsed - tFullStart) / (double) d3; // full rise
			h = easeInOut(t);
		}
		else if (elapsed < tHoldEnd)
		{
			h = 1.0;                                         // hold at the top
		}
		else
		{
			double t = (elapsed - tHoldEnd) / (double) d5;   // final descent
			h = 1.0 - easeInOut(t);
		}

		// Color blend is shared with the minimap tint so the two never drift apart.
		double mix = ClanTurfAnim.colorMix(config, elapsed);

		int height = (int) Math.round(maxHeight * clamp01(h));

		// Vibrato: ramps up over the final rise (the "lead"), peaks as the takeover lands at the
		// top, then decays to still during the hold. A tremor on the wall height, not position.
		int amp = config.vibratoAmplitude();
		if (amp > 0)
		{
			long leadMs = config.vibratoStartMs();
			long decayMs = config.vibratoDecayMs();
			long vibStart = tTop - leadMs;
			if (elapsed >= vibStart && elapsed < tHoldEnd)
			{
				double env;
				if (elapsed < tTop)
				{
					env = leadMs <= 0 ? 1.0 : (elapsed - vibStart) / (double) leadMs; // ramp up into the top
				}
				else
				{
					env = decayMs <= 0 ? 0.0 : Math.max(0.0, 1.0 - (elapsed - tTop) / (double) decayMs); // decay
				}
				double phase = elapsed - vibStart; // continuous oscillation across the whole window
				double vib = amp * env * Math.sin(2 * Math.PI * config.vibratoFrequencyHz() * phase / 1000.0);
				height += (int) Math.round(vib);
			}
		}

		Color base = lerp(animFrom, animTo, clamp01(mix));

		// Border animation off: keep the color fade (old -> new) but skip the wall, so the takeover
		// just recolors the flat ground boundary line.
		if (!config.boundaryAnimation())
		{
			height = 0;
		}

		Color lineCol = brighten(base, 60, config.outlineOpacity());
		Color fillCol = new Color(base.getRed(), base.getGreen(), base.getBlue(), barrierAlpha);
		drawBarrier(graphics, wv, lineCol, fillCol, height);
	}

	/**
	 * Draws the boundary: always a line along the ground; when {@code height > 0} also a
	 * translucent wall rising to that height, with a bright crest line along its top.
	 */
	private void drawBarrier(Graphics2D graphics, WorldView wv, Color lineColor, Color fillColor, int height)
	{
		WorldPoint[] corners = GrandExchangeArea.boundary();
		int n = corners.length;
		if (n < 2)
		{
			return;
		}

		// LocalPoint.fromWorld gives each boundary tile's center, which sits half a tile inside the
		// claimable footprint (a tile is claimable by its south-west corner but spans a full tile past
		// it), so the drawn line looked inset. Push each point half a tile out along the polygon's
		// outward normal so the border lines up with what you can actually claim. Winding decides which
		// way is "out": for a CCW loop an edge (dx,dy) faces normal (dy,-dx); CW flips it.
		final double halfTile = Perspective.LOCAL_TILE_SIZE / 2.0;
		double area2 = 0;
		for (int i = 0; i < n; i++)
		{
			WorldPoint a = corners[i];
			WorldPoint b = corners[(i + 1) % n];
			area2 += (double) a.getX() * b.getY() - (double) b.getX() * a.getY();
		}
		final double wind = area2 >= 0 ? 1.0 : -1.0;

		Point[] ground = new Point[n];
		Point[] top = new Point[n];
		for (int i = 0; i < n; i++)
		{
			LocalPoint lp = LocalPoint.fromWorld(wv, corners[i]);
			if (lp == null)
			{
				continue;
			}
			WorldPoint prev = corners[(i - 1 + n) % n];
			WorldPoint next = corners[(i + 1) % n];
			double nx = wind * ((corners[i].getY() - prev.getY()) + (next.getY() - corners[i].getY()));
			double ny = wind * (-(corners[i].getX() - prev.getX()) - (next.getX() - corners[i].getX()));
			double len = Math.hypot(nx, ny);
			if (len > 1e-6)
			{
				nx /= len;
				ny /= len;
			}
			LocalPoint out = new LocalPoint(
					(int) Math.round(lp.getX() + nx * halfTile),
					(int) Math.round(lp.getY() + ny * halfTile), wv);
			int plane = corners[i].getPlane();
			ground[i] = Perspective.localToCanvas(client, out, plane);
			top[i] = height <= 0 ? ground[i] : Perspective.localToCanvas(client, out, plane, height);
		}

		// Wall fill: each segment split into horizontal bands, tiling edge-to-edge (no overlap, so
		// no alpha stacking). Bands share vertices at each fraction, so there are no seams; the
		// per-band alpha fades toward the top for a dissolving-barrier look.
		if (height > 0)
		{
			int strips = Math.max(1, config.bandStrips());
			for (int i = 0; i < n; i++)
			{
				int j = (i + 1) % n;
				if (ground[i] == null || ground[j] == null || top[i] == null || top[j] == null)
				{
					continue;
				}
				for (int s = 0; s < strips; s++)
				{
					double f0 = s / (double) strips;
					double f1 = (s + 1) / (double) strips;
					Polygon quad = new Polygon();
					quad.addPoint(bandX(ground[i], top[i], f0), bandY(ground[i], top[i], f0));
					quad.addPoint(bandX(ground[j], top[j], f0), bandY(ground[j], top[j], f0));
					quad.addPoint(bandX(ground[j], top[j], f1), bandY(ground[j], top[j], f1));
					quad.addPoint(bandX(ground[i], top[i], f1), bandY(ground[i], top[i], f1));
					int a = (int) Math.round(fillColor.getAlpha() * bandFactor(s, strips));
					graphics.setColor(new Color(fillColor.getRed(), fillColor.getGreen(),
							fillColor.getBlue(), Math.max(0, Math.min(255, a))));
					graphics.fill(quad);
				}
			}
		}

		// Ground line only: a single continuous path (round joins, no stacked caps). The wall's
		// top is left open during the animation - no crest line - so there's just the one border.
		graphics.setColor(lineColor);
		graphics.setStroke(BARRIER_TOP_STROKE);
		strokeLoop(graphics, ground);
	}

	/**
	 * Draws a small banded wall around one tile: the four edges rise to {@code height}, filled in
	 * the clan color with the same bottom-opaque, top-transparent banding as the GE boundary wall.
	 * A tile-sized echo of the boundary, used as a near-player takeover flourish.
	 */
	private void drawTileWall(Graphics2D graphics, WorldView wv, LocalPoint lp, int plane,
			int height, Color color, double fade)
	{
		int half = Perspective.LOCAL_TILE_SIZE / 2;
		int cx = lp.getX();
		int cy = lp.getY();
		int[][] offs = {{-half, -half}, {half, -half}, {half, half}, {-half, half}}; // SW,SE,NE,NW

		Point[] g = new Point[4];
		Point[] t = new Point[4];
		for (int k = 0; k < 4; k++)
		{
			LocalPoint c = new LocalPoint(cx + offs[k][0], cy + offs[k][1], wv);
			g[k] = Perspective.localToCanvas(client, c, plane);
			t[k] = Perspective.localToCanvas(client, c, plane, height);
		}

		// Lift the wall to a vivid version of the clan's own hue. A dark clan color (say a deep green)
		// drawn translucent over the tiles below barely reads; flooring the brightness keeps the hue but
		// makes the wall glow. Already-bright clans are left essentially untouched.
		Color wall = energize(color);

		int strips = Math.max(1, config.bandStrips());
		int refAlpha = config.barrierOpacity();
		for (int k = 0; k < 4; k++)
		{
			int m = (k + 1) % 4;
			if (g[k] == null || g[m] == null || t[k] == null || t[m] == null)
			{
				continue;
			}
			for (int s = 0; s < strips; s++)
			{
				double f0 = s / (double) strips;
				double f1 = (s + 1) / (double) strips;
				Polygon quad = new Polygon();
				quad.addPoint(bandX(g[k], t[k], f0), bandY(g[k], t[k], f0));
				quad.addPoint(bandX(g[m], t[m], f0), bandY(g[m], t[m], f0));
				quad.addPoint(bandX(g[m], t[m], f1), bandY(g[m], t[m], f1));
				quad.addPoint(bandX(g[k], t[k], f1), bandY(g[k], t[k], f1));
				int a = (int) Math.round(refAlpha * bandFactor(s, strips) * fade);
				graphics.setColor(new Color(wall.getRed(), wall.getGreen(), wall.getBlue(),
						Math.max(0, Math.min(255, a))));
				graphics.fill(quad);
			}
		}
	}

	/** Mix a clan color toward white for the tile-wall effect, giving a lighter, slightly desaturated
	 * tint of the clan color. A same-hue "vivid" version blends into the same-color ground fill; adding
	 * white gives the wall contrast so it still reads inside fully tinted turf. 0 = clan color, 1 = white. */
	private static Color energize(Color c)
	{
		return lerp(c, Color.WHITE, 0.45);
	}

	/**
	 * Fill-alpha multiplier for band {@code s} of {@code strips} (0 = bottom). Interpolates from
	 * the bottom-band percent to the top-band percent, shaped by the fade curve: exponent 1 is a
	 * straight line, &gt;1 holds opaque near the ground then drops, &lt;1 drops off quickly.
	 */
	private double bandFactor(int s, int strips)
	{
		double bottom = clamp01(config.bandBottomPct() / 100.0);
		double top = clamp01(config.bandTopPct() / 100.0);
		double frac = strips <= 1 ? 0.0 : s / (double) (strips - 1);
		double curve = Math.max(0.05, config.bandCurve() / 100.0);
		double shaped = Math.pow(frac, curve);
		return bottom + (top - bottom) * shaped;
	}

	/** Canvas X interpolated up the wall face from ground (f=0) to top (f=1). */
	private static int bandX(Point ground, Point top, double f)
	{
		return (int) Math.round(ground.getX() + (top.getX() - ground.getX()) * f);
	}

	/** Canvas Y interpolated up the wall face from ground (f=0) to top (f=1). */
	private static int bandY(Point ground, Point top, double f)
	{
		return (int) Math.round(ground.getY() + (top.getY() - ground.getY()) * f);
	}

	/** Strokes a closed loop through the canvas points as one path, breaking at null (offscreen) gaps. */
	private static void strokeLoop(Graphics2D graphics, Point[] pts)
	{
		Path2D path = new Path2D.Double();
		boolean started = false;
		int n = pts.length;
		for (int i = 0; i <= n; i++)
		{
			Point p = pts[i % n];
			if (p == null)
			{
				started = false;
				continue;
			}
			if (!started)
			{
				path.moveTo(p.getX(), p.getY());
				started = true;
			}
			else
			{
				path.lineTo(p.getX(), p.getY());
			}
		}
		graphics.draw(path);
	}

	/** Total takeover animation length (all phases), used to bound the sparkle window. */
	private long animTotalMs()
	{
		return config.smallRiseMs() + config.smallFallMs() + config.fullRiseMs()
				+ config.holdMs() + config.fallMs();
	}

	private static double clamp01(double v)
	{
		return Math.max(0.0, Math.min(1.0, v));
	}

	/** Ease-out with a slight overshoot, so the wall pops up past its height and settles back. */
	private static double easeOutBack(double t)
	{
		double c1 = 1.70158;
		double c3 = c1 + 1;
		double x = clamp01(t) - 1;
		return 1 + c3 * x * x * x + c1 * x * x;
	}

	private static double easeInOut(double t)
	{
		t = clamp01(t);
		return t < 0.5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2;
	}

	/** Linear blend between two colors (t 0 = a, 1 = b). */
	private static Color lerp(Color a, Color b, double t)
	{
		t = clamp01(t);
		return new Color(
				(int) Math.round(a.getRed() + (b.getRed() - a.getRed()) * t),
				(int) Math.round(a.getGreen() + (b.getGreen() - a.getGreen()) * t),
				(int) Math.round(a.getBlue() + (b.getBlue() - a.getBlue()) * t));
	}

	private static Color brighten(Color c, int add, int alpha)
	{
		return new Color(
				Math.min(255, c.getRed() + add),
				Math.min(255, c.getGreen() + add),
				Math.min(255, c.getBlue() + add),
				alpha);
	}

}
