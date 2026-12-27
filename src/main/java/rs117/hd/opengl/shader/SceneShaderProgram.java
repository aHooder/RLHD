package rs117.hd.opengl.shader;

import static org.lwjgl.opengl.GL33C.*;
import static rs117.hd.HdPlugin.TEXTURE_UNIT_GAME;
import static rs117.hd.HdPlugin.TEXTURE_UNIT_NEBULA_MAP;
import static rs117.hd.HdPlugin.TEXTURE_UNIT_SHADOW_MAP;
import static rs117.hd.HdPlugin.TEXTURE_UNIT_TERRAIN_SHADOW_MAP;
import static rs117.hd.HdPlugin.TEXTURE_UNIT_TILED_LIGHTING_MAP;
import static rs117.hd.renderer.zone.ZoneRenderer.TEXTURE_UNIT_DISPLACEMENT_MAP;
import static rs117.hd.renderer.zone.ZoneRenderer.TEXTURE_UNIT_FACE_INDICES;
import static rs117.hd.renderer.zone.ZoneRenderer.TEXTURE_UNIT_MODEL_DATA;
import static rs117.hd.renderer.zone.ZoneRenderer.TEXTURE_UNIT_TEXTURED_FACES;

public class SceneShaderProgram extends ShaderProgram {
	protected final UniformTexture uniTextureArray = addUniformTexture("textureArray");
	protected final UniformTexture uniShadowMap = addUniformTexture("shadowMap");
	protected final UniformTexture uniTerrainShadowMap = addUniformTexture("terrainShadowMap");
	protected final UniformTexture uniTiledLightingTextureArray = addUniformTexture("tiledLightingArray");
	protected final UniformTexture uniDisplacementTexture = addUniformTexture("displacementTexture");
	protected final UniformTexture uniTextureFaces = addUniformTexBuffer("textureFaces");
	protected final UniformTexture uniModelData = addUniformTexBuffer("modelData");
	protected final UniformTexture uniFaceIndices = addUniformTexBuffer("faceIndices");
	protected final UniformTexture uniNebulaMap = addUniformTexture("nebulaMap");
	protected final UniformBool uniAllowDiscard = addUniformBool("sceneAllowDiscard");
	protected final UniformBool uniWaterPass = addUniformBool("sceneWaterPass");
	protected final UniformBool uniDynamicModel = addUniformBool("sceneDynamicModel");
	public final Uniform1f uniRoofFade = addUniform1f("roofFade");

	public SceneShaderProgram() {
		super(t -> t
			.add(GL_VERTEX_SHADER, "scene_vert.glsl")
			.add(GL_FRAGMENT_SHADER, "scene_frag.glsl"));
		uniAllowDiscard.ignoreMissing = true;
		uniWaterPass.ignoreMissing = true;
		uniDynamicModel.ignoreMissing = true;
		uniTiledLightingTextureArray.ignoreMissing = true;
		uniRoofFade.ignoreMissing = true;
		uniDisplacementTexture.ignoreMissing = true;
		uniTerrainShadowMap.ignoreMissing = true;
		uniNebulaMap.ignoreMissing = true;
	}

	@Override
	protected ShaderIncludes prepareIncludes(ShaderIncludes includes) {
		// Omit surface-water/sky-reflection source entirely for non-water variants. A GLSL #if
		// alone still makes our include expander load it and send it to the driver.
		boolean rendersWater = this instanceof Water || this instanceof Uber || this instanceof Legacy;
		if (!rendersWater)
			includes.excludeInclude("utils/water.glsl");
		if (this instanceof Water)
			includes.excludeInclude("utils/underwater.glsl");
		return includes
			.define("UBER_SCENE", this instanceof Uber)
			.define(
				"ALLOW_DISCARD",
				this instanceof Discard ||
				this instanceof Dynamic ||
				this instanceof WaterDiscard
			)
			.define("DYNAMIC_MODEL", this instanceof Dynamic)
			.define("WATER_PASS", this instanceof Water);
	}

	@Override
	public void use() {
		super.use();
		if (isUsingFallback()) {
			uniAllowDiscard.set(this instanceof Discard || this instanceof Dynamic || this instanceof WaterDiscard);
			uniWaterPass.set(this instanceof Water);
			uniDynamicModel.set(this instanceof Dynamic);
		}
	}

	@Override
	protected void initialize() {
		uniTextureArray.set(TEXTURE_UNIT_GAME);
		uniShadowMap.set(TEXTURE_UNIT_SHADOW_MAP);
		uniTerrainShadowMap.set(TEXTURE_UNIT_TERRAIN_SHADOW_MAP);
		uniTiledLightingTextureArray.set(TEXTURE_UNIT_TILED_LIGHTING_MAP);
		uniTextureFaces.set(TEXTURE_UNIT_TEXTURED_FACES);
		uniModelData.set(TEXTURE_UNIT_MODEL_DATA);
		uniFaceIndices.set(TEXTURE_UNIT_FACE_INDICES);
		uniDisplacementTexture.set(TEXTURE_UNIT_DISPLACEMENT_MAP);
		uniNebulaMap.set(TEXTURE_UNIT_NEBULA_MAP);
	}

	public static class Uber extends SceneShaderProgram {}

	public static class Dynamic extends SceneShaderProgram {}

	public static class Discard extends SceneShaderProgram {}

	public static class Water extends SceneShaderProgram {}

	public static class WaterDiscard extends Water {}

	public static class Legacy extends SceneShaderProgram {
		Legacy() {
			shaderTemplate.add(GL_GEOMETRY_SHADER, "scene_geom.glsl");
			uniTextureFaces.ignoreMissing = true;
			uniModelData.ignoreMissing = true;
			uniFaceIndices.ignoreMissing = true;
		}
	}
}
