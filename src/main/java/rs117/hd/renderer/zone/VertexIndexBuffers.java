package rs117.hd.renderer.zone;

import rs117.hd.utils.buffer.GLBuffer;

import static org.lwjgl.opengl.GL33C.*;
import static rs117.hd.renderer.zone.Zone.ZONE_VERTEX_NUM_BYTES;

/** One signed integer per vertex in each stream, preserving the packed path's index semantics. */
final class VertexIndexBuffers {
	final GLBuffer faces;
	final GLBuffer models;

	VertexIndexBuffers(String name, int usage, int storage) {
		faces = new GLBuffer(name + "::FaceIndices", GL_ARRAY_BUFFER, usage, storage);
		models = new GLBuffer(name + "::ModelIndices", GL_ARRAY_BUFFER, usage, storage);
	}

	void initialize(long vertexBytes) {
		long bytes = vertexBytes / ZONE_VERTEX_NUM_BYTES * Integer.BYTES;
		faces.initialize(bytes);
		models.initialize(bytes);
	}

	void map() {
		faces.map(GLBuffer.MAP_WRITE);
		models.map(GLBuffer.MAP_WRITE);
	}

	void unmap() {
		faces.mapped().syncViews();
		models.mapped().syncViews();
		faces.unmap();
		models.unmap();
	}

	void bind() {
		glBindBuffer(GL_ARRAY_BUFFER, faces.id);
		glEnableVertexAttribArray(1);
		glVertexAttribIPointer(1, 1, GL_INT, Integer.BYTES, 0);
		glBindBuffer(GL_ARRAY_BUFFER, models.id);
		glEnableVertexAttribArray(2);
		glVertexAttribIPointer(2, 1, GL_INT, Integer.BYTES, 0);
	}

	void destroy() {
		faces.destroy();
		models.destroy();
	}
}
