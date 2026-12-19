package com.minimundo.next.clone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import org.junit.Test;

/**
 * Reflect 缓存行为：继承链查找、负缓存（ROM 缺失字段只探测一次）、
 * 声明级查找与层级写入。
 */
public class ReflectTest {

    static class Base {
        private String inherited = "base";
        private static String staticField = "s";
        private String shadow = "base-shadow";

        private String baseOnly() {
            return "base";
        }
    }

    static class Child extends Base {
        private String own = "child";
        private String shadow = "child-shadow";
    }

    @Test
    public void findFieldWalksHierarchyAndCaches() {
        Field first = Reflect.findField(Child.class, "inherited");
        assertNotNull(first);
        assertSame(first, Reflect.findField(Child.class, "inherited"));
        assertEquals("base", Reflect.get(new Child(), "inherited"));
    }

    @Test
    public void findFieldMissingReturnsNullEveryTime() {
        assertNull(Reflect.findField(Child.class, "noSuchField"));
        assertNull(Reflect.findField(Child.class, "noSuchField"));
    }

    @Test
    public void declaredFieldOnlyMatchesDeclaringClass() {
        assertNotNull(Reflect.declaredField(Child.class, "own"));
        assertNull(Reflect.declaredField(Child.class, "inherited"));
        assertNotNull(Reflect.declaredField(Base.class, "inherited"));
        assertNull(Reflect.declaredField(Base.class, "noSuchField"));
    }

    @Test
    public void setAndGetInstanceField() {
        Child child = new Child();
        assertEquals(true, Reflect.set(child, "own", "changed"));
        assertEquals("changed", Reflect.get(child, "own"));
    }

    @Test
    public void setAndGetStaticFieldViaClassTarget() {
        assertEquals(true, Reflect.set(Child.class, "staticField", "sv"));
        assertEquals("sv", Reflect.get(Child.class, "staticField"));
    }

    @Test
    public void setAllInHierarchyWritesShadowedFields() throws Exception {
        Child child = new Child();
        Reflect.setAllInHierarchy(child, "shadow", "both");
        assertEquals("both", Reflect.declaredField(Base.class, "shadow").get(child));
        assertEquals("both", Reflect.declaredField(Child.class, "shadow").get(child));
    }

    @Test
    public void findMethodWalksHierarchyAndCaches() throws Exception {
        Method m = Reflect.findMethod(Child.class, "baseOnly");
        assertNotNull(m);
        assertSame(m, Reflect.findMethod(Child.class, "baseOnly"));
        assertNull(Reflect.findMethod(Child.class, "absentMethod"));
    }
}
