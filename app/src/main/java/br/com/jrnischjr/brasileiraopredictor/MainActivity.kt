package br.com.jrnischjr.brasileiraopredictor

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.Brush
import kotlin.math.cos
import kotlin.math.sin
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.layout.ContentScale
import androidx.core.content.ContextCompat
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.delay

private data class ItemRanking(
    val position: Int,
    val nickname: String,
    val points: Int,
    val correct: Int,
    val exactScores: Int,
    val movement: Int = 0,
    val movementStatus: String = "NEW"
)

class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            PredictorApp()
        }
    }
}

@Composable
fun PredictorApp() {
    val auth = remember { FirebaseAuth.getInstance() }
    val db = remember { FirebaseFirestore.getInstance() }
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    var introVisivel by remember { mutableStateOf(true) }
    var mensagemGoogle by remember { mutableStateOf("") }
    var usuarioLogado by remember { mutableStateOf(auth.currentUser != null) }
    var biometriaLiberada by remember { mutableStateOf(false) }

    val notificacoesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { }

    LaunchedEffect(usuarioLogado, biometriaLiberada) {
        if (usuarioLogado && biometriaLiberada && Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificacoesLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val googleSignInLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { resultado ->
        if (resultado.resultCode == Activity.RESULT_OK) {
            try {
                val conta = GoogleSignIn.getSignedInAccountFromIntent(resultado.data)
                    .getResult(ApiException::class.java)
                val usuario = auth.currentUser

                val credencial = GoogleAuthProvider.getCredential(conta.idToken, null)

                if (usuario == null) {
                    // O Google já foi vinculado à conta existente.
                    // O Firebase autentica o mesmo UID, preservando o histórico.
                    auth.signInWithCredential(credencial)
                        .addOnSuccessListener {
                            mensagemGoogle = "Login com Google realizado! Bem-vindo de volta. ✅"
                            usuarioLogado = true
                            biometriaLiberada = false
                        }
                        .addOnFailureListener { erro ->
                            mensagemGoogle = "Não foi possível entrar com Google: ${erro.localizedMessage ?: "tente novamente."}"
                        }
                } else if (!conta.email.equals(usuario.email, ignoreCase = true)) {
                    mensagemGoogle = "Escolha a mesma conta Google do seu cadastro: ${usuario.email}."
                } else if (usuario.providerData.any { it.providerId == "google.com" }) {
                    mensagemGoogle = "Sua conta Google já está vinculada."
                } else {
                    usuario.linkWithCredential(credencial)
                        .addOnSuccessListener {
                            mensagemGoogle = "Conta Google vinculada com sucesso! Seu histórico foi preservado. ✅"
                        }
                        .addOnFailureListener { erro ->
                            mensagemGoogle = when (erro) {
                                is com.google.firebase.auth.FirebaseAuthUserCollisionException ->
                                    "Esta conta Google já está vinculada a outro usuário."
                                else -> "Não foi possível vincular: ${erro.localizedMessage ?: "tente novamente."}"
                            }
                        }
                }
            } catch (erro: ApiException) {
                mensagemGoogle = "Login Google cancelado ou indisponível (código ${erro.statusCode})."
            } catch (erro: Exception) {
                mensagemGoogle = "Erro ao selecionar a conta Google: ${erro.localizedMessage ?: "tente novamente."}"
            }
        }
    }

    val vincularGoogle: () -> Unit = {
        val opcoes = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestIdToken("225614080330-nntuemb7tcurafgglidhoe0h3mlvrmr8.apps.googleusercontent.com")
            .requestEmail()
            .build()
        val cliente = GoogleSignIn.getClient(context, opcoes)
        cliente.signOut().addOnCompleteListener {
            googleSignInLauncher.launch(cliente.signInIntent)
        }
    }

    val preferencias = remember {
        context.getSharedPreferences(
            "predictor_prefs",
            Context.MODE_PRIVATE
        )
    }

    val emailsSalvos = remember {
        mutableStateListOf<String>().apply {
            addAll(
                preferencias.getStringSet(
                    "emails_salvos",
                    emptySet()
                )?.toList() ?: emptyList()
            )
        }
    }

    val salvarEmail: (String) -> Unit = { novoEmail ->
        val atualizados = (emailsSalvos + novoEmail).distinct()

        preferencias.edit()
            .putStringSet("emails_salvos", atualizados.toSet())
            .apply()

        emailsSalvos.clear()
        emailsSalvos.addAll(atualizados)
    }

    val times = listOf(
        "Flamengo", "Palmeiras", "Corinthians",
        "São Paulo", "Santos", "Vasco",
        "Fluminense", "Fortaleza", "Grêmio",
        "Vila Nova", "Atlético-MG", "Cruzeiro",
        "Bahia", "Athletico-PR", "Juventude",
        "Coritiba", "Novorizontino", "Vitória",
        "Red Bull Bragantino", "Mirassol"
    )

    var nome by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var senha by remember { mutableStateOf("") }
    var senhaVisivel by remember { mutableStateOf(false) }
    var time by remember { mutableStateOf("") }
    var cadastro by remember { mutableStateOf(true) }
    var menuAberto by remember { mutableStateOf(false) }
    var menuEmailsAberto by remember { mutableStateOf(false) }
    var mensagem by remember { mutableStateOf("") }
    var carregando by remember { mutableStateOf(false) }

    var nomeUsuario by remember { mutableStateOf("") }
    var autenticacaoIniciada by remember { mutableStateOf(false) }

    val fundo = when (time) {
        "Flamengo" -> Color(0xFFC8102E)
        "Palmeiras" -> Color(0xFF006437)
        "Corinthians" -> Color(0xFF292929)
        "São Paulo" -> Color(0xFFB00020)
        "Grêmio" -> Color(0xFF07529A)
        "Internacional" -> Color(0xFFC62828)
        "Santos" -> Color(0xFF333333)
        "Vasco" -> Color(0xFF202020)
        "Cruzeiro" -> Color(0xFF0755A5)
        "Fluminense" -> Color(0xFF7A1025)
        "Athletico-PR" -> Color(0xFFD00027)
        "Coritiba" -> Color(0xFF007A33)
        "Vila Nova" -> Color(0xFFDA291C)
        "Novorizontino" -> Color(0xFF1A1A1A)
        else -> Color(0xFF063B2B)
    }

    val iniciarBiometria: () -> Unit = {
        if (!autenticacaoIniciada && !biometriaLiberada) {
            if (activity == null) {
                mensagem = "Não foi possível iniciar a autenticação."
            } else {
                autenticacaoIniciada = true
                mensagem = ""

                val autenticadores =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        BiometricManager.Authenticators.BIOMETRIC_STRONG or
                            BiometricManager.Authenticators.DEVICE_CREDENTIAL
                    } else {
                        BiometricManager.Authenticators.BIOMETRIC_WEAK
                    }

                val gerente = BiometricManager.from(activity)
                val disponibilidade =
                    gerente.canAuthenticate(autenticadores)

                if (
                    disponibilidade !=
                    BiometricManager.BIOMETRIC_SUCCESS
                ) {
                    autenticacaoIniciada = false

                    mensagem = when (disponibilidade) {
                        BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE ->
                            "Este aparelho não possui leitor biométrico."

                        BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE ->
                            "Leitor biométrico temporariamente indisponível."

                        BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED ->
                            "Cadastre uma digital ou configure o bloqueio do celular."

                        else ->
                            "Não foi possível utilizar a autenticação deste aparelho."
                    }
                } else {
                    val executor =
                        ContextCompat.getMainExecutor(activity)

                    val prompt = BiometricPrompt(
                        activity,
                        executor,
                        object : BiometricPrompt.AuthenticationCallback() {

                            override fun onAuthenticationSucceeded(
                                result: BiometricPrompt.AuthenticationResult
                            ) {
                                super.onAuthenticationSucceeded(result)
                                biometriaLiberada = true
                                autenticacaoIniciada = false
                                mensagem = ""
                            }

                            override fun onAuthenticationFailed() {
                                super.onAuthenticationFailed()
                                mensagem = "Digital não reconhecida. Tente novamente."
                            }

                            override fun onAuthenticationError(
                                errorCode: Int,
                                errString: CharSequence
                            ) {
                                super.onAuthenticationError(
                                    errorCode,
                                    errString
                                )
                                autenticacaoIniciada = false
                                mensagem = errString.toString()
                            }
                        }
                    )

                    val construtor =
                        BiometricPrompt.PromptInfo.Builder()
                            .setTitle("Brasileirão, o Profeta")
                            .setSubtitle("Confirme sua identidade para continuar")
                            .setDescription(
                                "Use sua digital ou a credencial de bloqueio do celular."
                            )
                            .setAllowedAuthenticators(autenticadores)

                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                        construtor.setNegativeButtonText("Cancelar")
                    }

                    prompt.authenticate(construtor.build())
                }
            }
        }
    }

    LaunchedEffect(auth.currentUser?.uid) {
        val usuario = auth.currentUser

        if (usuario != null) {
            carregando = true

            db.collection("users")
                .document(usuario.uid)
                .get()
                .addOnSuccessListener { documento ->
                    nomeUsuario = documento.getString("name")
                        ?: usuario.email?.substringBefore("@")
                        ?: "Torcedor"

                    time = documento.getString("favoriteTeam") ?: ""
                    usuarioLogado = true
                    carregando = false
                }
                .addOnFailureListener {
                    mensagem = "Não foi possível carregar seu perfil."
                    usuarioLogado = false
                    carregando = false
                }
        }
    }

    LaunchedEffect(usuarioLogado, auth.currentUser?.uid) {
        if (
            usuarioLogado &&
            auth.currentUser != null &&
            !biometriaLiberada &&
            !autenticacaoIniciada
        ) {
            iniciarBiometria()
        }
    }

    MaterialTheme {
        if (introVisivel) {
            IntroSplash(onFinished = { introVisivel = false })
        } else if (usuarioLogado && biometriaLiberada) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(fundo)
            ) {
                TelaPrincipal(
                    nome = nomeUsuario,
                    time = time,
                    uid = auth.currentUser?.uid.orEmpty(),
                    emailGoogleVinculado = auth.currentUser?.providerData?.any { it.providerId == "google.com" } == true,
                    mensagemGoogle = mensagemGoogle,
                    onVincularGoogle = vincularGoogle,
                    onSair = {
                        val opcoesSaida = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
                            .requestIdToken("225614080330-nntuemb7tcurafgglidhoe0h3mlvrmr8.apps.googleusercontent.com")
                            .requestEmail()
                            .build()
                        GoogleSignIn.getClient(context, opcoesSaida).signOut()
                            .addOnCompleteListener {
                                auth.signOut()
                                usuarioLogado = false
                                biometriaLiberada = false
                                autenticacaoIniciada = false
                                cadastro = false
                                mensagem = ""
                                mensagemGoogle = ""
                                nomeUsuario = ""
                                time = ""
                            }
                    }
                )
            }
        } else if (usuarioLogado) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(fundo)
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    "BRASILEIRÃO, O PROFETA",
                    color = Color.White,
                    fontSize = 25.sp,
                    fontWeight = FontWeight.Bold
                )

                Spacer(modifier = Modifier.height(35.dp))

                Text(
                    "ACESSO PROTEGIDO",
                    color = Color.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold
                )

                Spacer(modifier = Modifier.height(15.dp))

                Text(
                    "Confirme sua identidade para acessar o aplicativo.",
                    color = Color.White,
                    fontSize = 16.sp
                )

                Spacer(modifier = Modifier.height(20.dp))

                if (mensagem.isNotEmpty()) {
                    Text(
                        mensagem,
                        color = Color.White,
                        fontSize = 14.sp
                    )
                    Spacer(modifier = Modifier.height(15.dp))
                }

                Button(
                    onClick = iniciarBiometria,
                    enabled = !autenticacaoIniciada &&
                        !biometriaLiberada
                ) {
                    Text("TENTAR NOVAMENTE")
                }

                TextButton(
                    onClick = {
                        auth.signOut()
                        usuarioLogado = false
                        biometriaLiberada = false
                        autenticacaoIniciada = false
                        cadastro = false
                        mensagem = ""
                    }
                ) {
                    Text(
                        "SAIR DA CONTA",
                        color = Color.White
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(fundo)
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Spacer(modifier = Modifier.height(35.dp))

                Text(
                    "BRASILEIRÃO",
                    color = Color.White,
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold
                )

                Text(
                    "PROFETA 2027",
                    color = Color.White,
                    fontSize = 23.sp,
                    fontWeight = FontWeight.Bold
                )

                Spacer(modifier = Modifier.height(25.dp))

                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Text(
                            if (cadastro) "CRIAR CONTA" else "ENTRAR",
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold
                        )

                        Spacer(modifier = Modifier.height(15.dp))

                        if (cadastro) {
                            OutlinedTextField(
                                value = nome,
                                onValueChange = { nome = it },
                                label = { Text("Seu nome") },
                                modifier = Modifier.fillMaxWidth()
                            )

                            Spacer(modifier = Modifier.height(10.dp))
                        }

                        Box {
                            OutlinedTextField(
                                value = email,
                                onValueChange = { email = it },
                                label = { Text("E-mail") },
                                modifier = Modifier.fillMaxWidth(),
                                trailingIcon = {
                                    if (emailsSalvos.isNotEmpty()) {
                                        TextButton(
                                            onClick = {
                                                menuEmailsAberto = true
                                            }
                                        ) {
                                            Text("▼")
                                        }
                                    }
                                }
                            )

                            DropdownMenu(
                                expanded = menuEmailsAberto,
                                onDismissRequest = {
                                    menuEmailsAberto = false
                                }
                            ) {
                                emailsSalvos.forEach { emailSalvo ->
                                    DropdownMenuItem(
                                        text = { Text(emailSalvo) },
                                        onClick = {
                                            email = emailSalvo
                                            menuEmailsAberto = false
                                        }
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        OutlinedTextField(
                            value = senha,
                            onValueChange = { senha = it },
                            label = { Text("Senha") },
                            modifier = Modifier.fillMaxWidth(),
                            visualTransformation = if (senhaVisivel)
                                VisualTransformation.None
                            else
                                PasswordVisualTransformation(),
                            trailingIcon = {
                                TextButton(
                                    onClick = {
                                        senhaVisivel = !senhaVisivel
                                    }
                                ) {
                                    Text(
                                        if (senhaVisivel) "Ocultar"
                                        else "Mostrar"
                                    )
                                }
                            }
                        )

                        if (cadastro) {
                            Spacer(modifier = Modifier.height(15.dp))

                            Text(
                                "ESCOLHA SEU TIME DO CORAÇÃO",
                                fontWeight = FontWeight.Bold
                            )

                            Box {
                                OutlinedButton(
                                    onClick = { menuAberto = true },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        if (time.isEmpty())
                                            "Selecionar time"
                                        else time
                                    )
                                }

                                DropdownMenu(
                                    expanded = menuAberto,
                                    onDismissRequest = {
                                        menuAberto = false
                                    }
                                ) {
                                    times.forEach { clube ->
                                        DropdownMenuItem(
                                            text = { Text(clube) },
                                            onClick = {
                                                time = clube
                                                menuAberto = false
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(20.dp))

                        Button(
                            onClick = {
                                if (
                                    email.isBlank() ||
                                    senha.isBlank() ||
                                    (cadastro && (
                                        nome.isBlank() || time.isBlank()
                                    ))
                                ) {
                                    mensagem = "Preencha todos os campos."
                                } else {
                                    carregando = true
                                    mensagem = ""

                                    if (cadastro) {
                                        auth.createUserWithEmailAndPassword(
                                            email.trim(),
                                            senha
                                        ).addOnCompleteListener { tarefa ->
                                            if (tarefa.isSuccessful) {
                                                val usuario = auth.currentUser!!

                                                val perfil = hashMapOf(
                                                    "name" to nome.trim(),
                                                    "email" to email.trim(),
                                                    "favoriteTeam" to time
                                                )

                                                db.collection("users")
                                                    .document(usuario.uid)
                                                    .set(perfil)
                                                    .addOnSuccessListener {
                                                        salvarEmail(email.trim())
                                                        nomeUsuario = nome.trim()
                                                        usuarioLogado = true
                                                        mensagem = ""
                                                        carregando = false
                                                    }
                                                    .addOnFailureListener { erro ->
                                                        mensagem =
                                                            "Erro ao salvar perfil: ${erro.message}"
                                                        carregando = false
                                                    }
                                            } else {
                                                mensagem =
                                                    tarefa.exception?.message
                                                        ?: "Erro ao criar conta."
                                                carregando = false
                                            }
                                        }
                                    } else {
                                        auth.signInWithEmailAndPassword(
                                            email.trim(),
                                            senha
                                        ).addOnCompleteListener { tarefa ->
                                            if (tarefa.isSuccessful) {
                                                salvarEmail(email.trim())
                                                val usuario = auth.currentUser!!

                                                db.collection("users")
                                                    .document(usuario.uid)
                                                    .get()
                                                    .addOnSuccessListener { documento ->
                                                        nomeUsuario =
                                                            documento.getString("name")
                                                                ?: email.substringBefore("@")

                                                        time =
                                                            documento.getString("favoriteTeam")
                                                                ?: ""

                                                        usuarioLogado = true
                                                        mensagem = ""
                                                        carregando = false
                                                    }
                                                    .addOnFailureListener { erro ->
                                                        mensagem =
                                                            "Erro ao carregar perfil: ${erro.message}"
                                                        carregando = false
                                                    }
                                            } else {
                                                mensagem =
                                                    tarefa.exception?.message
                                                        ?: "Erro ao entrar."
                                                carregando = false
                                            }
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !carregando
                        ) {
                            Text(
                                if (carregando) "AGUARDE..."
                                else if (cadastro) "CRIAR MINHA CONTA"
                                else "ENTRAR"
                            )
                        }

                        if (!cadastro) {
                            Spacer(modifier = Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = {
                                    mensagem = ""
                                    mensagemGoogle = ""
                                    vincularGoogle()
                                },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !carregando
                            ) {
                                Text("ENTRAR COM GOOGLE")
                            }
                            if (mensagemGoogle.isNotBlank()) {
                                Text(
                                    mensagemGoogle,
                                    color = Color.DarkGray,
                                    modifier = Modifier.padding(top = 8.dp)
                                )
                            }
                        }

                        TextButton(
                            onClick = {
                                cadastro = !cadastro
                                mensagem = ""
                            },
                            modifier = Modifier.align(Alignment.CenterHorizontally)
                        ) {
                            Text(
                                if (cadastro)
                                    "Já tenho conta. Entrar"
                                else
                                    "Não tenho conta. Cadastrar"
                            )
                        }

                        if (mensagem.isNotEmpty()) {
                            Text(
                                mensagem,
                                color = Color.DarkGray,
                                modifier = Modifier.padding(top = 10.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(25.dp))

                Text(
                    "ESTATÍSTICA • INTELIGÊNCIA • FUTEBOL",
                    color = Color.White,
                    fontSize = 11.sp
                )
            }
        }
    }
}


   
// Fase 3: identidade do time do coração. Cor do clube entra como
// moldura/destaque sobre fundo escuro; texto continua claro (contraste).
private fun corFundoDoClube(clube: String): Color = when (clube) {
    "Flamengo", "Vasco", "Corinthians", "Santos", "Atlético-MG", "Botafogo" -> Color(0xFF101010)
    "Palmeiras", "Juventude", "Coritiba" -> Color(0xFF071C12)
    "São Paulo", "Fluminense", "Athletico-PR", "Vitória" -> Color(0xFF19090C)
    "Grêmio", "Cruzeiro", "Bahia", "Fortaleza" -> Color(0xFF081629)
    "Internacional", "Vila Nova", "Red Bull Bragantino" -> Color(0xFF1B0808)
    "Novorizontino", "Mirassol" -> Color(0xFF171204)
    else -> Color(0xFF101820)
}

private fun corCartaoDoClube(clube: String): Color = when (clube) {
    "Flamengo" -> Color(0xFF281017)
    "Palmeiras" -> Color(0xFF123D29)
    "Corinthians", "Vasco", "Santos", "Botafogo", "Atlético-MG" -> Color(0xFF292929)
    "São Paulo" -> Color(0xFF42121A)
    "Grêmio", "Cruzeiro" -> Color(0xFF15385C)
    "Internacional" -> Color(0xFF491515)
    "Fluminense" -> Color(0xFF4A1425)
    "Bahia", "Fortaleza" -> Color(0xFF163D65)
    "Athletico-PR", "Vitória", "Red Bull Bragantino" -> Color(0xFF3D1216)
    "Vila Nova" -> Color(0xFF42120E)
    "Juventude", "Coritiba" -> Color(0xFF0F3320)
    "Novorizontino", "Mirassol" -> Color(0xFF38300F)
    else -> Color(0xFF263746)
}

private fun corDestaqueDoClube(clube: String): Color = when (clube) {
    "Flamengo", "Internacional", "São Paulo" -> Color(0xFFFF354D)
    "Palmeiras", "Juventude", "Coritiba" -> Color(0xFF4ADE80)
    "Corinthians", "Vasco", "Santos", "Atlético-MG", "Botafogo" -> Color(0xFFFFD54F)
    "Grêmio", "Cruzeiro", "Bahia", "Fortaleza" -> Color(0xFF55B8FF)
    "Fluminense" -> Color(0xFFE65B83)
    "Athletico-PR", "Vila Nova", "Vitória", "Red Bull Bragantino" -> Color(0xFFFF5252)
    "Novorizontino", "Mirassol" -> Color(0xFFFFE082)
    else -> Color(0xFFFFD54F)
}

// Cor fiel do clube para a moldura; sem escolha, dourado padrão.
private fun corMolduraDoClube(clube: String): Color = when (clube) {
    "Flamengo" -> Color(0xFFC8102E)
    "Palmeiras" -> Color(0xFF1E9E57)
    "Corinthians", "Atlético-MG", "Botafogo" -> Color(0xFF9E9E9E)
    "São Paulo" -> Color(0xFFD32F2F)
    "Santos" -> Color(0xFFF5F5F5)
    "Vasco" -> Color(0xFFBDBDBD)
    "Fluminense" -> Color(0xFFAD1457)
    "Fortaleza" -> Color(0xFF1E88E5)
    "Grêmio" -> Color(0xFF1E88E5)
    "Vila Nova" -> Color(0xFFDA291C)
    "Cruzeiro" -> Color(0xFF1976D2)
    "Bahia" -> Color(0xFF1E88E5)
    "Athletico-PR" -> Color(0xFFD00027)
    "Juventude" -> Color(0xFF2EAB66)
    "Coritiba" -> Color(0xFF2EAB66)
    "Novorizontino" -> Color(0xFFF9A825)
    "Vitória" -> Color(0xFFC62828)
    "Red Bull Bragantino" -> Color(0xFFD32F2F)
    "Mirassol" -> Color(0xFFF9A825)
    "Internacional" -> Color(0xFFC62828)
    else -> Color(0xFFFFD54F)
}

@Composable
fun TelaPrincipal(
    nome: String,
    time: String,
    uid: String,
    emailGoogleVinculado: Boolean,
    mensagemGoogle: String,
    onVincularGoogle: () -> Unit,
    onSair: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? Activity
    // Versão no topo, derivada do próprio APK (nunca hardcoded):
    // versionName + build N (versionCode 20000+N na edição 2027).
    val textoVersao = remember {
        try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val codigo: Long = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode
                else @Suppress("DEPRECATION") info.versionCode.toLong()
            val build: Long = if (codigo > 20000L) codigo - 20000L else codigo
            "Versão ${info.versionName ?: "2027"} • build $build"
        } catch (e: Exception) {
            ""
        }
    }
    val dbRanking = remember { FirebaseFirestore.getInstance() }
    var rankingTop10 by remember { mutableStateOf<List<ItemRanking>>(emptyList()) }
    var rankingCarregando by remember { mutableStateOf(false) }
    var rankingErro by remember { mutableStateOf("") }
    var rankingRodadaReferencia by remember { mutableStateOf(0) }
    var abaSelecionada by remember { mutableStateOf("Início") }
    var carregandoJogos by remember { mutableStateOf(false) }
    var erroJogos by remember { mutableStateOf("") }
    var ultimaAtualizacaoJogos by remember { mutableStateOf<String?>(null) }
    var rodadaSelecionada by remember { mutableStateOf<Int?>(null) }
    var menuRodadasAberto by remember { mutableStateOf(false) }
    // true quando o Worker responde 404 para a temporada ativa: a
    // temporada existe no contrato, mas ainda não tem jogos publicados.
    var temporadaSemJogos by remember { mutableStateOf(false) }
    var verificandoAtualizacao by remember { mutableStateOf(false) }
    var configuracoesAberto by remember { mutableStateOf(false) } // Fase 2 clean
    // Fase 3: time do coração escolhido no aparelho. null = nunca
    // escolheu aqui (vale o time do perfil); "" = padrão dourado.
    val preferenciasTema = remember {
        context.getSharedPreferences("predictor_prefs", Context.MODE_PRIVATE)
    }
    var timeCoracao by remember {
        mutableStateOf<String?>(
            if (preferenciasTema.contains("time_coracao"))
                preferenciasTema.getString("time_coracao", "") ?: ""
            else null
        )
    }
    var menuTimeCoracaoAberto by remember { mutableStateOf(false) }
    // Fase 4: controle das notificações de marco (Configurações) e
    // (revalidação de compilação na CI, sem mudança de comportamento)
    // diálogo de atualização (manual e automática da fase de teste).
    var marcosAtivos by remember {
        mutableStateOf(NotificacoesMarco.ativo(context))
    }
    var releaseDisponivel by remember { mutableStateOf<ReleaseInfo?>(null) }
    var checagemAutomaticaFeita by remember { mutableStateOf(false) }
    val timeTema = timeCoracao ?: time
    val clubesTema = listOf(
        "Flamengo", "Palmeiras", "Corinthians", "São Paulo", "Santos",
        "Vasco", "Fluminense", "Fortaleza", "Grêmio", "Vila Nova",
        "Atlético-MG", "Cruzeiro", "Bahia", "Athletico-PR", "Juventude",
        "Coritiba", "Novorizontino", "Vitória", "Red Bull Bragantino",
        "Mirassol"
    )
    var mensagemAtualizacao by remember { mutableStateOf("") }

    val jogos = remember {
        mutableStateListOf<org.json.JSONObject>()
    }

    LaunchedEffect(uid, abaSelecionada) {
        if (uid.isNotBlank() && abaSelecionada == "Início") {
            rankingCarregando = true
            rankingErro = ""
            // Ranking da edição ativa: documento `leaderboard/{editionId}`
            // dentro de `seasons/{season}/`. O caminho `seasons/2027/
            // leaderboard` (3 segmentos) é uma coleção, não um documento —
            // o documento é `leaderboard/{editionId}`, mesmo padrão de
            // `processing/{editionId}`. `rankings/2026` continua intacto
            // para a edição-laboratório e nunca é lido aqui.
            dbRanking.collection("seasons").document(EditionConfig.SEASON.toString())
                .collection("leaderboard").document(EditionConfig.EDITION_ID).get()
                .addOnSuccessListener { documento ->
                    rankingRodadaReferencia =
                        (documento.get("movementReferenceRound") as? Number)?.toInt() ?: 0
                    val registros = documento.get("top10") as? List<*>
                    rankingTop10 = registros.orEmpty().mapNotNull { bruto ->
                        val item = bruto as? Map<*, *> ?: return@mapNotNull null
                        ItemRanking(
                            position = (item["position"] as? Number)?.toInt() ?: 0,
                            nickname = item["nickname"]?.toString() ?: "Torcedor",
                            points = (item["points"] as? Number)?.toInt() ?: 0,
                            correct = (item["correct"] as? Number)?.toInt() ?: 0,
                            exactScores = (item["exactScores"] as? Number)?.toInt() ?: 0,
                            movement = (item["movement"] as? Number)?.toInt() ?: 0,
                            movementStatus = item["movementStatus"]?.toString() ?: "NEW"
                        )
                    }
                    rankingCarregando = false
                }
                .addOnFailureListener { erro ->
                    rankingErro = erro.localizedMessage ?: "Não foi possível carregar o ranking."
                    rankingCarregando = false
                }
        }
    }

    val corFundo = corFundoDoClube(timeTema)

    val corCartao = corCartaoDoClube(timeTema)

    val corDestaque = corDestaqueDoClube(timeTema)
    val corMoldura = corMolduraDoClube(timeTema)

    val abas = listOf("Início", "Jogos", "Tabela", "Palpites")

    BackHandler(enabled = abaSelecionada != "Início") {
        abaSelecionada = "Início"
    }

    // Fase 4: `silenciosa` é a checagem automática da fase de teste —
    // sem novidade ou com erro, nada aparece na tela; só o diálogo de
    // versão nova. A manual (botão nas Configurações) mostra o andamento
    // e o resultado, como antes.
    fun verificarAtualizacaoApp(silenciosa: Boolean = false) {
        val host = activity ?: return
        if (verificandoAtualizacao) return
        verificandoAtualizacao = true
        if (!silenciosa) {
            mensagemAtualizacao = "Consultando a versão oficial no GitHub..."
        }
        AtualizadorApp.verificar(host) { release, mensagem ->
            verificandoAtualizacao = false
            if (!silenciosa) {
                mensagemAtualizacao = mensagem
            }
            if (release != null) {
                releaseDisponivel = release
            }
        }
    }

    fun formatarDataBrasil(dataUtc: String): String {
        // Tabela básica da CBF (fallback Firestore): só a data-base da
        // rodada, sem horário — mostra a data e avisa, sem inventar hora.
        if (dataUtc.length == 10) {
            return try {
                val entrada = java.text.SimpleDateFormat(
                    "yyyy-MM-dd", java.util.Locale.US
                )
                val convertida = entrada.parse(dataUtc)
                    ?: return "Data a confirmar"
                val saida = java.text.SimpleDateFormat(
                    "dd/MM/yyyy", java.util.Locale("pt", "BR")
                )
                "${saida.format(convertida)} • horário a confirmar"
            } catch (e: Exception) {
                "Data a confirmar"
            }
        }
        return try {
            if (dataUtc.length < 19) {
                return "Data a confirmar"
            }

            val formatoEntrada = java.text.SimpleDateFormat(
                "yyyy-MM-dd'T'HH:mm:ss",
                java.util.Locale.US
            ).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }

            val dataConvertida = formatoEntrada.parse(dataUtc.substring(0, 19))
                ?: return "Data a confirmar"

            val formatoSaida = java.text.SimpleDateFormat(
                "dd/MM/yyyy • HH:mm",
                java.util.Locale("pt", "BR")
            ).apply {
                timeZone = java.util.TimeZone.getTimeZone("America/Sao_Paulo")
            }

            formatoSaida.format(dataConvertida)
        } catch (e: Exception) {
            "Data a confirmar"
        }
    }

    fun carregarJogos() {
        carregandoJogos = true
        erroJogos = ""
        temporadaSemJogos = false

        DadosBrasileirao.buscarJogos(context, EditionConfig.SEASON) { dados, erro, semJogos ->
            carregandoJogos = false

            if (semJogos) {
                // Temporada ativa sem jogos publicados: estado vazio
                // legítimo, não erro — e nunca mostra dados de 2026.
                temporadaSemJogos = true
                return@buscarJogos
            }

            if (dados != null) {
                ultimaAtualizacaoJogos = java.text.SimpleDateFormat(
    "HH:mm:ss",
    java.util.Locale.getDefault()
).format(java.util.Date())
                val lista = dados.optJSONArray("jogos")
                jogos.clear()

                if (lista != null) {
                    for (i in 0 until lista.length()) {
                        val jogo = lista.optJSONObject(i)
                        if (jogo != null) {
                            jogos.add(jogo)
                        }
                    }
                }

                jogos.forEach { jogo ->
                    val casa = nomeExibicaoClube(jogo.optJSONObject("mandante")?.optString("nome", "Mandante") ?: "Mandante")
                    val fora = nomeExibicaoClube(jogo.optJSONObject("visitante")?.optString("nome", "Visitante") ?: "Visitante")
                    AgendadorNotificacoes.agendar(context, jogo.optString("id", "$casa-$fora-${jogo.optString("data")}"), casa, fora, jogo.optString("data"))
                }

                if (jogos.isEmpty()) {
                    erroJogos = "Nenhum jogo foi encontrado."
                } else {
                    val proximoJogo = jogos.firstOrNull { jogo ->
                        val situacao = jogo.optString("situacao").uppercase()
                        situacao != "FINISHED" &&
                        situacao != "FINALIZADO" &&
                        situacao != "AWARDED"
                    }

                    if (rodadaSelecionada == null) {
    rodadaSelecionada =
        proximoJogo?.optString("rodada")?.toIntOrNull()
            ?: jogos.firstOrNull()?.optString("rodada")?.toIntOrNull()
}
                }
            } else {
                erroJogos = erro ?: "Não foi possível carregar os jogos."
            }
        }
    }

    // A Série A tem 38 rodadas. Mantém todas no seletor,
    // mesmo quando a API ainda não retornou partidas de uma rodada.
    val rodadasDisponiveis = (1..38).toList()

    val jogosDaRodada = jogos.filter {
        it.optString("rodada").toIntOrNull() == rodadaSelecionada
    }

    // Fase 4: atualização automática priorizada como primeira checagem
    // ao abrir (antes da carga de jogos), uma vez por abertura, em via
    // separada e silenciosa sem novidade/erro. SOMENTE fase de teste:
    // a chave ATUALIZACAO_AUTOMATICA_FASE_TESTE desliga tudo no build
    // Play Store (ver AtualizadorApp.kt).
    LaunchedEffect(Unit) {
        if (AtualizadorApp.ATUALIZACAO_AUTOMATICA_FASE_TESTE &&
            !checagemAutomaticaFeita
        ) {
            checagemAutomaticaFeita = true
            verificarAtualizacaoApp(silenciosa = true)
        }
    }

    // Carrega o calendário ao entrar na área autenticada, sem depender da aba Jogos.
    // O WorkManager mantém os lembretes mesmo se o processo for encerrado ou o aparelho reiniciar.
    LaunchedEffect(Unit) {
        if (jogos.isEmpty() && !carregandoJogos) {
            carregarJogos()
        }

        // Atualiza o calendário periodicamente sem consultar a API a cada minuto.
        while (true) {
            delay(6 * 60 * 60 * 1000L)
            if (!carregandoJogos) {
                carregarJogos()
            }
        }
    }
    // Fase 3: contador de rodada pronto-mas-oculto. Só aparece com
    // data real de jogo futuro/hoje na base da edição; sem tabela
    // importada fica oculto — nunca estimar data de jogo.
    val textoContadorRodada: String? = run {
        val formato = java.text.SimpleDateFormat(
            "yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US
        ).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        val fuso = java.util.TimeZone.getTimeZone("America/Sao_Paulo")
        fun diaLocal(momento: java.util.Date): Long {
            val cal = java.util.Calendar.getInstance(fuso)
            cal.time = momento
            cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
            cal.set(java.util.Calendar.MINUTE, 0)
            cal.set(java.util.Calendar.SECOND, 0)
            cal.set(java.util.Calendar.MILLISECOND, 0)
            return cal.timeInMillis / 86400000L
        }
        val hoje = diaLocal(java.util.Date())
        val proximo = jogos.mapNotNull { jogo ->
            val situacao = jogo.optString("situacao").uppercase()
            if (situacao == "FINISHED" || situacao == "FINALIZADO" ||
                situacao == "AWARDED") return@mapNotNull null
            val dataBruta = jogo.optString("data", "")
            if (dataBruta.length < 19) return@mapNotNull null
            val data = try {
                formato.parse(dataBruta.substring(0, 19))
            } catch (_: Exception) { null } ?: return@mapNotNull null
            val dias = diaLocal(data) - hoje
            if (dias < 0) null else dias to jogo.optString("rodada")
        }.minByOrNull { it.first }
        when {
            proximo == null -> null
            proximo.first == 0L ->
                if (proximo.second.isNotBlank()) "⚽ Rodada ${proximo.second} é hoje!"
                else "⚽ Tem jogo hoje!"
            proximo.first == 1L ->
                if (proximo.second.isNotBlank()) "⏳ Falta 1 dia para a rodada ${proximo.second}"
                else "⏳ Falta 1 dia para o próximo jogo"
            else ->
                if (proximo.second.isNotBlank())
                    "⏳ Faltam ${proximo.first} dias para a rodada ${proximo.second}"
                else "⏳ Faltam ${proximo.first} dias para o próximo jogo"
        }
    }

    // Fase 3: tema do clube para botões/diálogos, texto claro sobre escuro.
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = corDestaque,
            onPrimary = Color.Black,
            background = corFundo,
            onBackground = Color.White,
            surface = corCartao,
            onSurface = Color.White,
            outline = corMoldura
        )
    ) {
    // Fase 4: diálogo de atualização em Compose, no tema do clube —
    // título em destaque, texto claro sobre fundo escuro, botões
    // legíveis (lição do aviso escuro). Vale para a checagem manual e
    // para a automática da fase de teste.
    releaseDisponivel?.let { release ->
        AlertDialog(
            onDismissRequest = { releaseDisponivel = null },
            containerColor = corCartao,
            title = {
                Text(
                    "Atualização disponível",
                    color = corDestaque,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    "${release.versionName}\n\n" +
                        release.notes.ifBlank {
                            "Uma nova versão está pronta para instalação."
                        } +
                        "\n\nDeseja baixar e instalar agora?",
                    color = Color.White
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        releaseDisponivel = null
                        activity?.let { host ->
                            AtualizadorApp.baixarEInstalar(host, release) { resultado ->
                                mensagemAtualizacao = resultado
                            }
                        }
                    }
                ) {
                    Text("BAIXAR E INSTALAR", color = corDestaque)
                }
            },
            dismissButton = {
                TextButton(onClick = { releaseDisponivel = null }) {
                    Text("DEPOIS", color = Color.White)
                }
            }
        )
    }
    Column(
    modifier = Modifier
        .fillMaxSize()
        .background(corFundo)
        .border(3.dp, corMoldura) // Fase 3: moldura do time do coração
        .navigationBarsPadding()
) {
    
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(18.dp)
        ) {
            SelectionContainer {
                Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        "BRASILEIRÃO",
                        color = Color.White,
                        fontSize = 27.sp,
                        fontWeight = FontWeight.Black
                    )
                    Text(
                        "PROFETA 2027 • BY NISCH",
                        color = corDestaque,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                    if (textoVersao.isNotBlank()) {
                        Text(
                            textoVersao,
                            color = Color.LightGray,
                            fontSize = 11.sp
                        )
                    }
                    // Fase 2 clean: status de dados único no topo, derivado
                    // da busca real de jogos. Ausência nunca vira ✅.
                    Text(
                        when {
                            carregandoJogos -> "Buscando dados ⚠️"
                            erroJogos.isNotEmpty() -> "Erro ao buscar dados ⛔"
                            temporadaSemJogos -> "Temporada sem jogos publicados"
                            ultimaAtualizacaoJogos != null ->
                                "Dados atualizados ✅ • $ultimaAtualizacaoJogos"
                            else -> "Buscando dados ⚠️"
                        },
                        color = Color.LightGray,
                        fontSize = 11.sp
                    )
                    // Fase 3: contador só com data real (oculto sem tabela).
                    if (textoContadorRodada != null) {
                        Text(
                            textoContadorRodada,
                            color = corDestaque,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(22.dp))

            when (abaSelecionada) {
                "Início" -> {
                    Text(
                        "Olá, $nome! 👋",
                        color = Color.White,
                        fontSize = 23.sp,
                        fontWeight = FontWeight.Bold
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = corCartao
                        )
                    ) {
                        Column(modifier = Modifier.padding(20.dp)) {
                            Text(
                                "SEU TIME DO CORAÇÃO",
                                color = Color.LightGray
                            )
                            Text(
                                if (timeTema.isBlank()) "✨ Padrão dourado"
                                else "⚽ $timeTema",
                                color = corDestaque,
                                fontSize = 25.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(25.dp))

                    Text(
                        "CENTRAL DO CAMPEONATO",
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    listOf(
                        "⚽ Jogos da rodada" to "Jogos",
                        "🏆 Classificação" to "Tabela",
                        "🎯 Palpites inteligentes" to "Palpites"
                    ).forEach { item ->
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 5.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = corCartao
                            ),
                            onClick = { abaSelecionada = item.second }
                        ) {
                            Text(
                                item.first,
                                color = Color.White,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(20.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(22.dp))

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = corCartao)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                "🏆 RANKING DOS TORCEDORES ${EditionConfig.SEASON}",
                                color = corDestaque,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                if (rankingRodadaReferencia > 0)
                                    "Top 10 • Atualização diária às 06h • Rodada $rankingRodadaReferencia"
                                else
                                    "Top 10 • Atualização diária às 06h • Aguardando rodada completa",
                                color = Color.LightGray,
                                fontSize = 11.sp
                            )
                            if (rankingRodadaReferencia > 0) {
                                Text(
                                    "↑ Subiu • ↓ Caiu • → Manteve • NOVO = estreia",
                                    color = Color.LightGray,
                                    fontSize = 10.sp
                                )
                            }
                            Spacer(modifier = Modifier.height(12.dp))

                            when {
                                rankingCarregando && rankingTop10.isEmpty() -> {
                                    Text("Carregando ranking...", color = Color.White, fontSize = 13.sp)
                                }
                                rankingErro.isNotBlank() && rankingTop10.isEmpty() -> {
                                    Text(
                                        "Ranking temporariamente indisponível.",
                                        color = Color.LightGray,
                                        fontSize = 13.sp
                                    )
                                }
                                rankingTop10.isEmpty() -> {
                                    Text(
                                        "A classificação será exibida após a primeira apuração.",
                                        color = Color.LightGray,
                                        fontSize = 13.sp
                                    )
                                }
                                else -> {
                                    rankingTop10.forEach { participante ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                "${participante.position}. ${participante.nickname}",
                                                color = Color.White,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.weight(1f)
                                            )
                                            when (participante.movementStatus) {
                                                "UP" -> Text(
                                                    "↑ ${participante.movement}",
                                                    color = Color(0xFF4ADE80),
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                                "DOWN" -> Text(
                                                    "↓ ${kotlin.math.abs(participante.movement)}",
                                                    color = Color(0xFFFF5252),
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                                "SAME" -> Text(
                                                    "→",
                                                    color = Color.LightGray,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                                "PENDING" -> Text(
                                                    "—",
                                                    color = Color.LightGray,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                                else -> Text(
                                                    "NOVO",
                                                    color = Color(0xFF64B5F6),
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text(
                                                "${participante.points} pts",
                                                color = corDestaque,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                        Text(
                                            "${participante.correct} acertos • ${participante.exactScores} placares exatos",
                                            color = Color.LightGray,
                                            fontSize = 10.sp
                                        )
                                        if (participante.position != rankingTop10.size) {
                                            HorizontalDivider(color = Color.White.copy(alpha = 0.10f))
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(22.dp))

                    // Fase 2 clean: administrativo recolhido em Configurações.
                    OutlinedButton(
                        onClick = { configuracoesAberto = !configuracoesAberto },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (configuracoesAberto) "⚙️ Configurações ▴" else "⚙️ Configurações ▾")
                    }

                    if (configuracoesAberto) {
                        Spacer(modifier = Modifier.height(12.dp))
                    // Fase 3: escolha do time do coração (tema na hora).
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = corCartao)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                "❤️ TIME DO CORAÇÃO",
                                color = corDestaque,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                if (timeTema.isBlank())
                                    "Tema atual: padrão dourado. Escolha seu time e o app veste as cores dele."
                                else
                                    "Tema atual: $timeTema. Troque quando quiser, muda na hora.",
                                color = Color.White,
                                fontSize = 13.sp
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            OutlinedButton(
                                onClick = { menuTimeCoracaoAberto = true },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("ESCOLHER TIME DO CORAÇÃO")
                            }
                        }
                    }
                    if (menuTimeCoracaoAberto) {
                        AlertDialog(
                            onDismissRequest = { menuTimeCoracaoAberto = false },
                            title = { Text("Time do coração ❤️") },
                            text = {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 460.dp)
                                        .verticalScroll(rememberScrollState())
                                ) {
                                    TextButton(
                                        onClick = {
                                            timeCoracao = ""
                                            preferenciasTema.edit()
                                                .putString("time_coracao", "")
                                                .apply()
                                            menuTimeCoracaoAberto = false
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            "✨ Padrão dourado (sem time)",
                                            modifier = Modifier.fillMaxWidth(),
                                            textAlign = TextAlign.Start,
                                            color = if (timeTema.isBlank())
                                                corDestaque
                                            else MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                    clubesTema.forEach { clube ->
                                        TextButton(
                                            onClick = {
                                                timeCoracao = clube
                                                preferenciasTema.edit()
                                                    .putString("time_coracao", clube)
                                                    .apply()
                                                menuTimeCoracaoAberto = false
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text(
                                                "● ",
                                                color = corMolduraDoClube(clube),
                                                fontWeight = FontWeight.Bold
                                            )
                                            Text(
                                                clube,
                                                modifier = Modifier.fillMaxWidth(),
                                                textAlign = TextAlign.Start,
                                                color = if (timeTema == clube)
                                                    corDestaque
                                                else MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(
                                    onClick = { menuTimeCoracaoAberto = false }
                                ) {
                                    Text("FECHAR")
                                }
                            }
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    // Fase 4: controle das notificações de marco. Os
                    // lembretes de jogo (30 min antes) continuam como
                    // estavam, fora deste interruptor.
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = corCartao)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "🔔 NOTIFICAÇÕES DE MARCO",
                                    color = corDestaque,
                                    fontWeight = FontWeight.Bold
                                )
                                Switch(
                                    checked = marcosAtivos,
                                    onCheckedChange = { ligado ->
                                        marcosAtivos = ligado
                                        NotificacoesMarco.definirAtivo(context, ligado)
                                    }
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                "Avisa quando os palpites da rodada estiverem " +
                                    "prontos e quando a rodada encerrar, com " +
                                    "os seus pontos. Uma vez por marco, sem repetir.",
                                color = Color.White,
                                fontSize = 13.sp
                            )
                        }
                    }
                    // Fase 4: procurar atualização fora da loja só existe
                    // na fase de teste (chave em AtualizadorApp.kt).
                    if (AtualizadorApp.ATUALIZACAO_AUTOMATICA_FASE_TESTE) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = { verificarAtualizacaoApp() },
                        enabled = !verificandoAtualizacao,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (verificandoAtualizacao) "VERIFICANDO ATUALIZAÇÃO..." else "PROCURAR ATUALIZAÇÃO")
                    }
                    }
                    if (mensagemAtualizacao.isNotBlank()) {
                        Text(
                            mensagemAtualizacao,
                            color = Color.White,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(vertical = 6.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = corCartao)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                if (emailGoogleVinculado) "CONTA GOOGLE VINCULADA ✅" else "PROTEJA SEU ACESSO",
                                color = corDestaque,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                if (emailGoogleVinculado)
                                    "Sua conta Google está conectada ao mesmo perfil e histórico."
                                else
                                    "Vincule o Google à sua conta atual para facilitar os próximos acessos sem perder seus palpites.",
                                color = Color.White,
                                fontSize = 13.sp
                            )
                            if (!emailGoogleVinculado) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Button(onClick = onVincularGoogle) {
                                    Text("VINCULAR CONTA GOOGLE")
                                }
                            }
                            if (mensagemGoogle.isNotBlank()) {
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(mensagemGoogle, color = Color.White, fontSize = 12.sp)
                            }
                        }
                    }

                        Spacer(modifier = Modifier.height(12.dp))

                        OutlinedButton(
                            onClick = onSair,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("SAIR / TROCAR DE CONTA")
                        }
                    }
                }

                "Jogos" -> {
                    Text(
                        "⚽ JOGOS DO BRASILEIRÃO ${EditionConfig.SEASON}",
                        color = corDestaque,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Text(
    "Calendário oficial • Horário de Brasília",
    color = Color.LightGray,
    fontSize = 12.sp
)

Spacer(modifier = Modifier.height(5.dp))

Spacer(modifier = Modifier.height(15.dp))

                    if (carregandoJogos) {
                        CircularProgressIndicator(color = corDestaque)
                        Text(
                            "Buscando partidas...",
                            color = Color.White,
                            modifier = Modifier.padding(top = 10.dp)
                        )
                    }

                    if (erroJogos.isNotEmpty()) {
                        Text(
                            erroJogos,
                            color = Color.White,
                            fontSize = 14.sp
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        Button(onClick = { carregarJogos() }) {
                            Text("TENTAR NOVAMENTE")
                        }
                    }

                    if (temporadaSemJogos) {
                        Text(
                            "🏆 A temporada ${EditionConfig.SEASON} ainda não tem jogos publicados.",
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )

                        Spacer(modifier = Modifier.height(8.dp))

                        Text(
                            "Assim que a CBF divulgar a tabela, o calendário aparece aqui.",
                            color = Color.LightGray,
                            fontSize = 13.sp
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        Button(onClick = { carregarJogos() }) {
                            Text("TENTAR NOVAMENTE")
                        }
                    }

                    if (jogos.isNotEmpty()) {
                        Text(
                            "${jogos.size} partidas no campeonato",
                            color = corDestaque,
                            fontWeight = FontWeight.Bold
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        Box {
                            OutlinedButton(
                                onClick = {
                                    menuRodadasAberto = true
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    if (rodadaSelecionada != null)
                                        "⚽  RODADA $rodadaSelecionada  ▼"
                                    else
                                        "SELECIONAR RODADA"
                                )
                            }

                            if (menuRodadasAberto) {
                                AlertDialog(
                                    onDismissRequest = {
                                        menuRodadasAberto = false
                                    },
                                    title = {
                                        Text("Selecionar rodada")
                                    },
                                    text = {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(max = 460.dp)
                                                .verticalScroll(rememberScrollState())
                                        ) {
                                            rodadasDisponiveis.forEach { rodada ->
                                                TextButton(
                                                    onClick = {
                                                        rodadaSelecionada = rodada
                                                        menuRodadasAberto = false
                                                    },
                                                    modifier = Modifier.fillMaxWidth()
                                                ) {
                                                    Text(
                                                        "RODADA $rodada",
                                                        modifier = Modifier.fillMaxWidth(),
                                                        textAlign = TextAlign.Start,
                                                        color = if (rodadaSelecionada == rodada)
                                                            corDestaque else MaterialTheme.colorScheme.onSurface
                                                    )
                                                }
                                            }
                                        }
                                    },
                                    confirmButton = {
                                        TextButton(
                                            onClick = {
                                                menuRodadasAberto = false
                                            }
                                        ) {
                                            Text("FECHAR")
                                        }
                                    }
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        Text(
                            "${jogosDaRodada.size} jogos nesta rodada",
                            color = Color.LightGray,
                            fontSize = 12.sp
                        )

                        jogosDaRodada.forEach { jogo ->
                            val mandante = jogo.optJSONObject("mandante")
                            val visitante = jogo.optJSONObject("visitante")
                            val placar = jogo.optJSONObject("placar")

                            val nomeMandante =
                                nomeExibicaoClube(mandante?.optString("nome", "Mandante")
                                    ?: "Mandante")

                            val nomeVisitante =
                                nomeExibicaoClube(visitante?.optString("nome", "Visitante")
                                    ?: "Visitante")

                            val golsMandante =
                                placar?.optInt("mandante", -1) ?: -1

                            val golsVisitante =
                                placar?.optInt("visitante", -1) ?: -1

                            val data = jogo.optString("data", "")
                            val dataExibida = formatarDataBrasil(data)

                            val situacao =
                                jogo.optString("situacao", "A confirmar")

                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 5.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = corCartao
                                )
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(14.dp)
                                ) {
                                    Text(
                                        "RODADA $rodadaSelecionada",
                                        color = corDestaque,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )

                                    Text(
                                        dataExibida,
                                        color = Color.LightGray,
                                        fontSize = 11.sp
                                    )

                                    Spacer(modifier = Modifier.height(10.dp))

                                    
Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically
) {
    Row(
        modifier = Modifier.weight(1f),
        verticalAlignment = Alignment.CenterVertically
    ) {
        EscudoClube(
            url = mandante?.optString("escudo"),
            nome = nomeMandante,
            tamanho = 30.dp
        )

        Spacer(modifier = Modifier.width(6.dp))

        Text(
            nomeMandante,
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold
        )
    }

    Text(
        if (golsMandante >= 0 && golsVisitante >= 0)
            "$golsMandante x $golsVisitante"
        else
            " x ",
        color = corDestaque,
        fontSize = 18.sp,
        fontWeight = FontWeight.Black
    )

    Row(
        modifier = Modifier.weight(1f),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            nomeVisitante,
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold
        )

        Spacer(modifier = Modifier.width(6.dp))

        EscudoClube(
            url = visitante?.optString("escudo"),
            nome = nomeVisitante,
            tamanho = 30.dp
        )
    }
}


                                    Spacer(modifier = Modifier.height(8.dp))

                                    Text(
                                        situacao,
                                        color = Color.LightGray,
                                        fontSize = 11.sp
                                    )
                                }
                            }
                        }
                    }
                }

                "Tabela" -> {
    TelaTabela(
        corDestaque = corDestaque,
        corCartao = corCartao
    )
}
                
                "Palpites" -> {
                    TelaPalpites(
                        corDestaque = corDestaque,
                        corCartao = corCartao,
                        uid = uid
                    )
                }
            }
            }
        }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(corCartao)
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            abas.forEach { aba ->
                TextButton(onClick = { abaSelecionada = aba }) {
                    Text(
                        aba,
                        color = if (abaSelecionada == aba)
                            corDestaque else Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp
                    )
                }
            }
        }
    }
    }
}


@Composable
private fun IntroSplash(onFinished: () -> Unit) {
    var assinaturaVisivel by remember { mutableStateOf(false) }
    val view = LocalView.current
    val activity = view.context as? Activity
    val window = activity?.window

    DisposableEffect(window, view) {
        val controller = window?.let { WindowInsetsControllerCompat(it, view) }
        controller?.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    val transicao = rememberInfiniteTransition(label = "orbita_escudos")
    val angulo by transicao.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 8000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "rotacao_escudos"
    )

    LaunchedEffect(Unit) {
        delay(2500)
        assinaturaVisivel = true
        delay(1500)
        onFinished()
    }

    // Participantes oficiais da Série A 2027.
    // Escudos embutidos no app (res/drawable/escudo_*.png) — a intro não baixa
    // nada da internet e não mostra estado de "carregando".
    // Fontes: crests.football-data.org (18 clubes, IDs verificados via Worker)
    // e Wikipedia (Vila Nova — sem ID confirmado no football-data.org).
    // Novorizontino: football-data.org id 4358 (confirmado pelo escudo).
    val clubes: List<Pair<String, Int>> = listOf(
        "Flamengo" to R.drawable.escudo_flamengo,
        "Palmeiras" to R.drawable.escudo_palmeiras,
        "Corinthians" to R.drawable.escudo_corinthians,
        "São Paulo" to R.drawable.escudo_sao_paulo,
        "Santos" to R.drawable.escudo_santos,
        "Vasco" to R.drawable.escudo_vasco,
        "Fluminense" to R.drawable.escudo_fluminense,
        "Fortaleza" to R.drawable.escudo_fortaleza,
        "Grêmio" to R.drawable.escudo_gremio,
        "Vila Nova" to R.drawable.escudo_vila_nova,
        "Atlético-MG" to R.drawable.escudo_atletico_mg,
        "Cruzeiro" to R.drawable.escudo_cruzeiro,
        "Bahia" to R.drawable.escudo_bahia,
        "Athletico-PR" to R.drawable.escudo_athletico_pr,
        "Juventude" to R.drawable.escudo_juventude,
        "Coritiba" to R.drawable.escudo_coritiba,
        "Novorizontino" to R.drawable.escudo_novorizontino,
        "Vitória" to R.drawable.escudo_vitoria,
        "Red Bull Bragantino" to R.drawable.escudo_bragantino,
        "Mirassol" to R.drawable.escudo_mirassol
    )

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF090B10), Color(0xFF26070D), Color(0xFF08090D))
                )
            ),
        contentAlignment = Alignment.Center
    ) {
        val raio = minOf(maxWidth.value, maxHeight.value) * 0.36f

        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            clubes.forEachIndexed { index, clube ->
                val base = (2.0 * Math.PI * index / clubes.size) +
                    Math.toRadians(angulo.toDouble())
                val x = (cos(base) * raio).toFloat().dp
                val y = (sin(base) * raio).toFloat().dp

                Box(
                    modifier = Modifier
                        .offset(x = x, y = y)
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(Color.White)
                        .padding(4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    // Iniciais só como segurança caso o recurso local falte
                    // (nunca deve acontecer: os 20 escudos estão no app).
                    Text(
                        text = clube.first.split(" ")
                            .take(2)
                            .joinToString("") { it.take(1) }
                            .uppercase(),
                        color = Color(0xFF202020),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Black
                    )
                    // Escudo local (baixado no app — sem requisição de rede na intro).
                    Image(
                        painter = painterResource(id = clube.second),
                        contentDescription = "Escudo do ${clube.first}",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit
                    )
                }
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Image(
                    painter = painterResource(id = R.drawable.brasileirao_predictor_icon),
                    contentDescription = "Brasileirão, o Profeta",
                    modifier = Modifier.size(142.dp)
                )
                Text("🏆", fontSize = 54.sp)
            }
        }

        Text(
            text = "By Nisch",
            color = Color.White,
            fontSize = 25.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 3.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 44.dp)
                .alpha(if (assinaturaVisivel) 1f else 0f)
        )
    }
}
