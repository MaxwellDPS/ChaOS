#pragma once
#define PROPERTY_VALUE_MAX 92
int property_get(const char *k, char *v, const char *def);
int property_set(const char *k, const char *v);
