#ifndef LUMINA_LIGHT_ALIAS_BUILD_GLSL
#define LUMINA_LIGHT_ALIAS_BUILD_GLSL

shared float aliasScale[ALIAS_BUILD_CAPACITY];
shared float aliasProb[ALIAS_BUILD_CAPACITY];
shared uint aliasTarget[ALIAS_BUILD_CAPACITY];
shared uint aliasSmall[ALIAS_BUILD_CAPACITY];
shared uint aliasLarge[ALIAS_BUILD_CAPACITY];

void buildVoseAlias(uint count, float total, uint lane) {
    if (lane == 0u) {
        if (!(total > 0.0)) {
            for (uint i = 0u; i < count; ++i) {
                aliasProb[i] = 1.0;
                aliasTarget[i] = i;
            }
        } else {
            uint smallTop = 0u;
            uint largeTop = 0u;
            float scale = float(count) / total;
            for (uint i = 0u; i < count; ++i) {
                float s = max(aliasScale[i], 0.0) * scale;
                aliasScale[i] = s;
                if (s < 1.0) aliasSmall[smallTop++] = i;
                else aliasLarge[largeTop++] = i;
            }
            while (smallTop > 0u && largeTop > 0u) {
                uint s = aliasSmall[--smallTop];
                uint l = aliasLarge[--largeTop];
                aliasProb[s] = clamp(aliasScale[s], 0.0, 1.0);
                aliasTarget[s] = l;
                float rem = (aliasScale[l] + aliasScale[s]) - 1.0;
                aliasScale[l] = rem;
                if (rem < 1.0) aliasSmall[smallTop++] = l;
                else aliasLarge[largeTop++] = l;
            }
            while (largeTop > 0u) {
                uint l = aliasLarge[--largeTop];
                aliasProb[l] = 1.0;
                aliasTarget[l] = l;
            }
            while (smallTop > 0u) {
                uint s = aliasSmall[--smallTop];
                aliasProb[s] = 1.0;
                aliasTarget[s] = s;
            }
        }
    }
    barrier();
}

#endif
