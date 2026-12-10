package com.example.cinema.client.media;

import com.example.cinema.client.media.audio.speaker.SpeakerDataProfile;
import com.google.gson.JsonParser;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class AvReceiverPlaybackDirectivityTest {
	@Test
	void offAxisProfileLowersTheSharedTapGain() {
		SpeakerDataProfile profile = syntheticProfile();
		Vec3 front = new Vec3(0.0, 0.0, 0.0);
		Vec3 forward = new Vec3(0.0, 0.0, 1.0);
		double onAxis = AvReceiverPlayback.speakerDirectivityGain(profile,
			front, forward, new Vec3(0.0, 0.0, 4.0), 4.0, null, false,
			20.0, 50.0, 101.325, null);
		double offAxis = AvReceiverPlayback.speakerDirectivityGain(profile,
			front, forward, new Vec3(6.928, 0.0, 4.0), 4.0, null, false,
			20.0, 50.0, 101.325, null);
		assertTrue(onAxis > 0.0);
		assertTrue(offAxis < onAxis * 0.95,
			"the 60-degree profile cut must lower the RT/specular tap gain: "
				+ "on=" + onAxis + " off=" + offAxis);
	}

	private static SpeakerDataProfile syntheticProfile() {
		String json = """
			{
			  "id": "synthetic-directivity",
			  "type": "floorstanding",
			  "pattern": "measured",
			  "frequencyRange": [40, 20000],
			  "frequencies": [1000, 2000],
			  "onAxis": [0, 0],
			  "horizontal": [
			    {"angle": 0, "spl": [0, 0]},
			    {"angle": 60, "spl": [-6, -6]}
			  ]
			}
			""";
		return SpeakerDataProfile.fromJson(
			JsonParser.parseString(json).getAsJsonObject());
	}
}
