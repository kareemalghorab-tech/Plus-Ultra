package eg.kareem.pulse;
final class Lang {
 static volatile boolean ar;
 static String pick(String en,String arabic){return ar?arabic:en;}
}
