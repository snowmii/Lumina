package me.snowmii.lumina.vk;

public record ProfileLabel(int id, String name) {
	public ProfileLabel {
		if (id < 0) throw new IllegalArgumentException("id must be >= 0");
		if (name == null || name.isBlank()) throw new IllegalArgumentException("name must not be blank");
	}
}
